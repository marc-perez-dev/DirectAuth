// Smoke tests de DirectAuth contra un servidor de desarrollo real. Uso: node tests.js [filtro]
const fs = require('fs')
const path = require('path')
const crypto = require('crypto')
const Vec3 = require('vec3')
const T = require('./lib')

const L = T.lang()
const PW = 'secret1'
const SPAWN = [0.5, -60, 0.5]
const filter = process.argv[2] ? new RegExp(process.argv[2], 'i') : null
const test = (name, fn) => (!filter || filter.test(name)) ? T.test(name, fn) : Promise.resolve()

// --- Helpers ---
async function joinOk (name, ip, opts) {
  const b = await T.join(name, ip, opts)
  T.assert(b.spawned, `${name} did not spawn (kick: ${b.kickReason})`)
  return b
}
async function register (name, ip, pw = PW, opts) {
  const b = await joinOk(name, ip, opts)
  await T.expect(b, L.msgWelcome)
  await T.sleep(1100) // registrationDelay
  T.send(b, `/register ${pw}`)
  await T.expect(b, L.msgRegistered)
  return b
}
async function login (name, ip, pw = PW) {
  const b = await joinOk(name, ip)
  await T.expect(b, new RegExp(`${T.re(L.msgLoginRequest).source}|${T.re(L.msgSessionRestored).source}`))
  if (b.msgs.some((m) => T.re(L.msgSessionRestored).test(m))) return b
  T.send(b, `/login ${pw}`)
  await T.expect(b, L.msgAuthenticated)
  return b
}
async function logout (b) {
  T.send(b, '/logout')
  await T.expectKick(b, L.msgLogoutSuccess)
}
let adminBot = null
async function admin () {
  // El mismo bot mientras siga conectado: entrar otra vez con su nombre desde su IP lo echaría sin
  // dejarle sesión de gracia
  if (adminBot && adminBot.connected) return adminBot
  if (adminBot) await T.waitGone('Admin')
  const first = !adminBot
  adminBot = first ? await register('Admin', '127.0.0.60') : await login('Admin', '127.0.0.60')
  if (first) await T.rcon('op Admin')
  return adminBot
}
async function adminCmd (cmd, pattern, timeout) {
  const a = await admin()
  T.send(a, cmd)
  return T.expect(a, pattern, timeout)
}
const exists = (rel) => fs.existsSync(path.join(T.WORLD, rel))

// --- Verificación en dos pasos (los códigos los calcula lib.js, como una app de autenticación) ---
const { nextCode, wrongCode } = T
/** Líneas de chat recibidas desde la última marca (sin los recordatorios de la jaula, que van a la barra de acción). */
const chatLines = (b) => b.msgs.slice(b.mark).filter((m) =>
  ![L.msgAuthReminder, L.msgTwoFactorReminder, L.msgTwoFactorSetupReminder].some((r) => T.re(r).test(m)))
/** Activa la verificación en dos pasos de un jugador autenticado. Devuelve el secreto. */
async function enable2fa (b) {
  T.send(b, '/2fa')
  await T.expect(b, L.msgTwoFactorScanTypeCode)
  const secret = await T.expectSecret(b)
  T.send(b, `/2fa ${await nextCode(secret)}`)
  await T.expect(b, L.msgTwoFactorEnabled)
  return secret
}
/** /login con la contraseña y después el código (con el cooldown de loginCooldownMs entre ambos). */
async function login2fa (name, ip, secret, pw = PW) {
  const b = await joinOk(name, ip)
  await T.expect(b, L.msgLoginRequest)
  T.send(b, `/login ${pw}`)
  await T.expect(b, L.msgTwoFactorCodeRequest)
  await T.sleep(1100)
  T.send(b, `/2fa ${await nextCode(secret)}`)
  await T.expect(b, L.msgAuthenticated)
  return b
}
const rconTest = async (cmd) => /Test passed/.test(await T.rcon(cmd))

;(async () => {
  await T.setConfig({ loginCooldownMs: 1000 })

  // ========== Registro ==========
  await test('register: delay, length bounds, success, hash format', async () => {
    const b = await joinOk('RegA', '127.0.0.3')
    await T.expect(b, L.msgWelcome)
    T.send(b, `/register ${PW}`)
    await T.expect(b, L.errRegistrationCooldown)
    await T.sleep(1100)
    T.send(b, '/register abc')
    T.assert(/at least 4 /.test(await T.expect(b, L.errPasswordTooShort)), 'min length not formatted')
    T.send(b, '/register ' + 'x'.repeat(40))
    T.assert(/longer than 32 /.test(await T.expect(b, L.errPasswordTooLong)), 'max length not formatted')
    T.send(b, `/register ${PW}`)
    await T.expect(b, L.msgRegistered)
    const u = T.user('RegA')
    T.assert(u && T.verifiesLikeOldVersions(u.passwordHash, PW), `hash not readable by 1.1/1.2: ${u && u.passwordHash}`)
    T.assert(u.registrationIp === '127.0.0.3', `bad ip ${u.registrationIp}`)
    T.send(b, `/register ${PW}`)
    await T.expect(b, L.errAlreadyAuthenticated)
  })

  await test('register: second /register in the same tick is rejected while the first runs', async () => {
    const b = await joinOk('RegDbl', '127.0.0.4')
    await T.sleep(1100)
    b.mark = b.msgs.length
    b.chat(`/register ${PW}`)
    b.chat(`/register ${PW}`)
    await T.expect(b, L.errOperationPending)
    await T.expect(b, L.msgRegistered)
    T.assert(T.db("SELECT COUNT(*) c FROM users WHERE username = 'regdbl'")[0].c === 1, 'expected exactly one row')
  })

  await test('register: maxAccountsPerIP is atomic under concurrent registrations', async () => {
    await T.setConfig({ maxAccountsPerIP: 1 })
    try {
      const [a, b] = await Promise.all([joinOk('RaceA', '127.0.0.5'), joinOk('RaceB', '127.0.0.5')])
      await T.sleep(1100)
      a.mark = a.msgs.length; b.mark = b.msgs.length
      a.chat(`/register ${PW}`); b.chat(`/register ${PW}`)
      const any = new RegExp(`${T.re(L.msgRegistered).source}|${T.re(L.errIpLimitReached).source}`)
      const ra = await T.expect(a, any); const rb = await T.expect(b, any)
      const ok = [ra, rb].filter((m) => T.re(L.msgRegistered).test(m)).length
      T.assert(ok === 1, `expected exactly one registration, got ${ok}: ${ra} / ${rb}`)
      T.assert(T.db("SELECT COUNT(*) c FROM users WHERE registrationIp = '127.0.0.5'")[0].c === 1, 'expected one row for the IP')
    } finally {
      await T.setConfig({ maxAccountsPerIP: 5 })
    }
  })

  // ========== Login ==========
  await test('login: wrong password counter, cooldown, success restores position', async () => {
    let b = await register('Pos', '127.0.0.6')
    await T.rcon('tp Pos 40 -60 40')
    await T.sleep(500)
    await logout(b)
    b = await joinOk('Pos', '127.0.0.6')
    await T.expect(b, L.msgLoginRequest)
    T.assert(T.near(await T.posOf('Pos'), SPAWN), `not moved to spawn: ${await T.posOf('Pos')}`)
    T.send(b, '/login wrongpw')
    T.assert(/\(1\/5/.test(await T.expect(b, L.errWrongPassword)), 'counter not 1/5')
    T.send(b, `/login ${PW}`)
    await T.expect(b, L.errCooldown)
    await T.sleep(1100)
    T.send(b, `/login ${PW}`)
    await T.expect(b, L.msgAuthenticated)
    await T.sleep(300)
    T.assert(T.near(await T.posOf('Pos'), [40.5, -60, 40.5]), `position not restored: ${await T.posOf('Pos')}`)
    T.send(b, '/login ' + PW)
    await T.expect(b, L.errAlreadyAuthenticated)
  })

  await test('login: unregistered player gets errNotRegistered', async () => {
    const b = await joinOk('Nobody', '127.0.0.7')
    await T.expect(b, L.msgWelcome)
    T.send(b, `/login ${PW}`)
    await T.expect(b, L.errNotRegistered)
  })

  // ========== Jaula ==========
  await test('jail: chat, commands, movement, Q-drop, offhand swap, pick item, container click, creative slot, block break, damage, effects, armor stand', async () => {
    const JAIL = process.env.JAIL || 'Jail'
    let b = await register(JAIL, process.env.JAIL_IP || '127.0.0.8')
    await T.rcon(`give ${JAIL} minecraft:diamond 5`)
    await T.rcon(`give ${JAIL} minecraft:iron_helmet 1`)
    await T.rcon(`item replace entity ${JAIL} inventory.0 with minecraft:emerald`)
    await T.sleep(300)
    await logout(b)
    const obs = await register(JAIL + 'O', '127.0.0.9')
    b = await joinOk(JAIL, process.env.JAIL_IP || '127.0.0.8')
    await T.expect(b, L.msgLoginRequest)
    await T.sleep(500)

    // Chat: bloqueado y no llega a los demás, ni a las mods que leen el chat (la IA de MCA)
    obs.mark = obs.msgs.length
    await T.rcon('datest clear')
    T.send(b, 'hello_secret_chat')
    await T.expect(b, L.msgUseCommands)
    await T.expectNo(obs, /hello_secret_chat/, 800)
    T.assert(!(await T.datestLog(JAIL)).some((e) => e.startsWith('chat:')), 'a mod saw the chat of a jailed player')

    // Comandos fuera de la lista blanca
    T.send(b, '/me hi')
    await T.expect(b, L.msgUseCommands)
    T.send(b, '/directauth confirm')
    await T.expect(b, L.msgUseCommands)

    // Movimiento
    const start = await T.posOf(JAIL)
    b.setControlState('forward', true); b.setControlState('sprint', true)
    await T.sleep(1500)
    b.clearControlStates()
    await T.sleep(500)
    T.assert(T.near(await T.posOf(JAIL), start, 1.6), `moved from ${start} to ${await T.posOf(JAIL)}`)

    // Q (soltar el stack de la mano)
    await T.rcon('kill @e[type=item]')
    const diamond = b.inventory.items().find((i) => i.name === 'diamond')
    T.assert(diamond, 'no diamond in client inventory')
    b.setQuickBarSlot(diamond.slot - 36)
    await T.sleep(200)
    b.mark = b.msgs.length
    b._client.write('block_dig', { status: 3, location: { x: 0, y: 0, z: 0 }, face: 0, sequence: 0 })
    await T.expect(b, L.msgNoDrop)
    await T.sleep(500)
    T.assert(await T.countItem(JAIL, 'minecraft:diamond') === 5, 'diamonds dropped with Q')
    T.assert(!(await rconTest('execute if entity @e[type=item]')), 'item entity exists after Q')

    // Clic en el inventario (tirar fuera de la ventana)
    await Promise.race([b.tossStack(b.inventory.items().find((i) => i.name === 'diamond')).catch(() => {}), T.sleep(2000)])
    await T.sleep(500)
    T.assert(await T.countItem(JAIL, 'minecraft:diamond') === 5, 'diamonds dropped via container click')
    T.assert(!(await rconTest('execute if entity @e[type=item]')), 'item entity exists after container click')

    // Ranura de creativo
    await T.rcon(`gamemode creative ${JAIL}`)
    await T.sleep(300)
    const Item = require('prismarine-item')('1.21.1')
    const mcData = require('minecraft-data')('1.21.1')
    b._client.write('set_creative_slot', { slot: 40, item: Item.toNotch(new Item(mcData.itemsByName.diamond_block.id, 64)) })
    await T.sleep(500)
    T.assert(await T.countItem(JAIL, 'minecraft:diamond_block') === 0, 'creative slot packet gave items')
    await T.rcon(`gamemode survival ${JAIL}`)

    // F (cambiar a la otra mano) y botón central (llevar un objeto del inventario a la barra)
    const inOffhand = () => rconTest(`execute if data entity ${JAIL} Inventory[{Slot:-106b}]`)
    const emeraldInSlot9 = () => rconTest(`execute if data entity ${JAIL} Inventory[{Slot:9b,id:"minecraft:emerald"}]`)
    b.setQuickBarSlot(b.inventory.items().find((i) => i.name === 'diamond').slot - 36)
    await T.sleep(200)
    b._client.write('block_dig', { status: 6, location: { x: 0, y: 0, z: 0 }, face: 0, sequence: 0 })
    b._client.write('pick_item', { slot: 9 })
    await T.sleep(500)
    T.assert(!(await inOffhand()), 'F moved the held item to the offhand')
    T.assert(await emeraldInSlot9(), 'pick item moved an inventory item to the hotbar')

    // Romper bloque
    const p = (await T.posOf(JAIL)).map(Math.floor)
    await T.rcon(`setblock ${p[0]} ${p[1] - 1} ${p[2]} minecraft:grass_block`)
    await T.sleep(300)
    const below = b.blockAt(new Vec3(p[0], p[1] - 1, p[2]))
    await Promise.race([b.dig(below).catch(() => {}), T.sleep(2500)])
    b.stopDigging && b.stopDigging()
    T.assert(await rconTest(`execute if block ${p[0]} ${p[1] - 1} ${p[2]} minecraft:grass_block`), 'block was broken')

    // Daño
    await T.rcon(`damage ${JAIL} 6`)
    await T.sleep(300)
    T.assert(b.health === 20, `took damage: ${b.health}`)

    // Efectos congelados
    await T.rcon(`effect give ${JAIL} minecraft:speed 30`)
    await T.sleep(2500)
    const dur1 = Number((await T.rcon(`data get entity ${JAIL} active_effects[0].duration`)).match(/(\d+)\s*$/)?.[1])
    T.assert(dur1 >= 595, `effect duration ticked down while jailed: ${dur1}`)

    // Armor stand (INTERACT_AT) con el casco en la mano
    await T.rcon(`summon minecraft:armor_stand ${p[0] + 1.5} ${p[1]} ${p[2] + 0.5}`)
    await T.sleep(500)
    const helmet = b.inventory.items().find((i) => i.name === 'iron_helmet')
    b.setQuickBarSlot(helmet.slot - 36)
    await T.sleep(200)
    const stand = Object.values(b.entities).find((e) => e.name === 'armor_stand')
    T.assert(stand, 'armor stand not visible')
    await b.activateEntityAt(stand, stand.position.offset(0, 1.8, 0)).catch(() => {})
    await b.activateEntity(stand).catch(() => {})
    await T.sleep(500)
    T.assert(await T.countItem(JAIL, 'minecraft:iron_helmet') === 1, 'helmet left the inventory')
    T.assert(!(await rconTest('execute if entity @e[type=armor_stand,nbt={ArmorItems:[{},{},{},{id:"minecraft:iron_helmet"}]}]')), 'armor stand got the helmet')
    await T.rcon('kill @e[type=armor_stand]')

    // Tras el login todo vuelve a funcionar y el efecto vuelve a correr
    T.send(b, `/login ${PW}`)
    await T.expect(b, L.msgAuthenticated)
    await T.sleep(2000)
    const dur2 = Number((await T.rcon(`data get entity ${JAIL} active_effects[0].duration`)).match(/(\d+)\s*$/)?.[1])
    T.assert(dur2 < dur1 - 20, `effect not ticking after login: ${dur1} -> ${dur2}`)
    obs.mark = obs.msgs.length
    T.send(b, 'hello_after_login')
    await T.expect(obs, /hello_after_login/)
    // Control positivo: las mods ven el chat tras /login (y la validación del chat sigue cuadrando)
    T.assert((await T.datestLog(JAIL)).includes('chat:hello_after_login'), 'control: mods did not see the chat after /login')

    // Controles positivos: tras el login sí se puede cambiar de mano, usar el botón central,
    // tirar y romper
    await T.sleep(500)
    b._client.write('pick_item', { slot: 9 })
    await T.sleep(500)
    T.assert(!(await emeraldInSlot9()), 'control: pick item did nothing after login')
    b.setQuickBarSlot(b.inventory.items().find((i) => i.name === 'diamond').slot - 36)
    await T.sleep(200)
    b._client.write('block_dig', { status: 6, location: { x: 0, y: 0, z: 0 }, face: 0, sequence: 0 })
    await T.sleep(500)
    T.assert(await inOffhand(), 'control: F did not swap hands after login')
    b._client.write('block_dig', { status: 6, location: { x: 0, y: 0, z: 0 }, face: 0, sequence: 0 })
    await T.sleep(500)
    const d2 = b.inventory.items().find((i) => i.name === 'diamond')
    b.setQuickBarSlot(d2.slot - 36)
    await T.sleep(200)
    b._client.write('block_dig', { status: 4, location: { x: 0, y: 0, z: 0 }, face: 0, sequence: 0 })
    await T.sleep(500)
    T.assert(await T.countItem(JAIL, 'minecraft:diamond') === 4, 'control: Q did not drop after login')
    await Promise.race([b.tossStack(b.inventory.items().find((i) => i.name === 'diamond')).catch(() => {}), T.sleep(2000)])
    await T.sleep(500)
    T.assert(await T.countItem(JAIL, 'minecraft:diamond') === 0, 'control: tossStack did not drop after login')
    await T.sleep(1000)
    // La Y del cliente puede quedar una milésima por debajo de -60: sin margen, floor() mira un bloque más abajo
    const q = [b.entity.position.x, b.entity.position.y + 0.001, b.entity.position.z].map(Math.floor)
    const under = b.blockAt(new Vec3(q[0] + 1, q[1] - 1, q[2]))
    if (!(under && under.name === 'grass_block')) {
      throw new Error(`control: unexpected block ${under && under.name} at ${q[0] + 1} ${q[1] - 1} ${q[2]} (bot at ${b.entity.position}, server ${await T.posOf(JAIL)})`)
    }
    const t0 = Date.now()
    let dug = false
    await Promise.race([b.dig(under).then(() => { dug = true }).catch((e) => console.log('      control dig error:', e.message)), T.sleep(10000)])
    await T.sleep(300)
    if (!dug) console.log('      control dig did not finish in', Date.now() - t0, 'ms; onGround', b.entity.onGround, 'pos', b.entity.position)
    T.assert(!(await rconTest(`execute if block ${q[0] + 1} ${q[1] - 1} ${q[2]} minecraft:grass_block`)), 'control: could not break a block after login')
  })

  await test('jail: login timeout kicks', async () => {
    await T.setConfig({ loginTimeout: 3 })
    try {
      const b = await joinOk('Slow', '127.0.0.10')
      await T.expectKick(b, L.msgTimeout, 8000)
    } finally {
      await T.setConfig({ loginTimeout: 60 })
    }
  })

  const DEAD = process.env.DEAD || 'Dead'
  await test('jail: login timeout kicks a player who joins dead and never respawns', async () => {
    const NAME = process.env.DEADTO || 'DeadTo'
    const b = await register(NAME, '127.0.0.16', PW, { options: { respawn: false } })
    await T.rcon(`kill ${NAME}`)
    await T.sleep(800)
    T.assert(b.health === 0, `bot not dead: ${b.health}`)
    await T.quit(b)
    await T.waitGone(NAME)
    await T.setConfig({ loginTimeout: 3 })
    try {
      // Control positivo: un jugador autenticado y muerto, sin reaparecer, no se expulsa
      const OK = process.env.DEADOK || 'DeadOk'
      const ok = await register(OK, '127.0.0.18', PW, { options: { respawn: false } })
      await T.rcon(`kill ${OK}`)
      // Desde otra IP (sin sesión de gracia): en la jaula y en la pantalla de muerte, sin reaparecer
      const d = await joinOk(NAME, '127.0.0.17', { options: { respawn: false } })
      T.assert(d.joinedDead, 'did not join dead')
      await T.expect(d, L.msgLoginRequest)
      await T.expectKick(d, L.msgTimeout, 8000)
      await T.sleep(1500)
      T.assert(ok.health === 0, `control: ${OK} not dead: ${ok.health}`)
      T.assert(ok.connected && new RegExp(`\\b${OK}\\b`).test(await T.rcon('list')), `control: the logged-in dead player was disconnected (${ok.kickReason})`)
      await T.quit(ok)
    } finally {
      await T.setConfig({ loginTimeout: 60 })
    }
  })

  await test('respawn while jailed goes to world spawn, keeps anchor charge; /login uses the anchor', async () => {
    const b = await register(DEAD, process.env.DEAD_IP || '127.0.0.12', PW, { options: { respawn: false } })
    // Plataforma con un nexo cargado en el Nether
    // Mantener cargado el chunk del nexo para poder comprobarlo aunque no haya nadie en el Nether
    await T.rcon('execute in minecraft:the_nether run forceload add 0 0 15 15')
    // La plataforma antes de llevar al jugador: si no, puede caer a la lava mientras se construye
    // (fill falla hasta que el chunk forzado se carga)
    for (let i = 0; i < 100 && !/Successfully/.test(await T.rcon('execute in minecraft:the_nether run fill 6 69 6 14 75 14 minecraft:air')); i++) await T.sleep(100)
    await T.rcon('execute in minecraft:the_nether run fill 6 69 6 14 69 14 minecraft:obsidian')
    await T.rcon('execute in minecraft:the_nether run setblock 10 70 10 minecraft:respawn_anchor[charges=2]')
    T.assert(await rconTest('execute in minecraft:the_nether if block 10 70 10 minecraft:respawn_anchor[charges=2]'), 'anchor setup failed')
    await T.rcon(`execute in minecraft:the_nether run tp ${DEAD} 10.5 70 12.5`)
    let anchor = null
    for (let i = 0; i < 100 && !(anchor && anchor.name === 'respawn_anchor'); i++) { await T.sleep(100); anchor = b.blockAt(new Vec3(10, 70, 10)) }
    T.assert(anchor && anchor.name === 'respawn_anchor', `anchor not visible: ${anchor && anchor.name}`)
    await b.activateBlock(anchor)
    await T.sleep(800)
    const spawnDim = await T.rcon(`data get entity ${DEAD} respawn`)
    const spawnDim2 = await T.rcon(`data get entity ${DEAD} SpawnDimension`)
    T.assert(/the_nether/.test(spawnDim + spawnDim2), `spawn not set at the anchor: ${spawnDim} ${spawnDim2}`)
    // Morir en otro sitio del Nether y salir sin reaparecer
    await T.rcon(`execute in minecraft:the_nether run tp ${DEAD} 13.5 70 13.5`)
    await T.sleep(500)
    await T.rcon(`kill ${DEAD}`)
    await T.sleep(800)
    T.assert(b.health === 0, `bot not dead: ${b.health}`)
    T.assert(await rconTest('execute in minecraft:the_nether if block 10 70 10 minecraft:respawn_anchor[charges=2]'), 'anchor charge changed before rejoin')
    await T.quit(b)
    // Volver desde otra IP (sin sesión de gracia), muerto
    const d = await joinOk(DEAD, process.env.DEAD_IP2 || '127.0.0.13', { options: { respawn: false } })
    await T.expect(d, L.msgLoginRequest)
    T.assert(d.joinedDead, 'did not join dead')
    T.assert(await rconTest('execute in minecraft:the_nether if block 10 70 10 minecraft:respawn_anchor[charges=2]'), 'anchor charge changed on join')
    d.respawn()
    await T.sleep(2500)
    T.assert((await T.dimOf(DEAD)) === 'minecraft:overworld', `respawned in ${await T.dimOf(DEAD)}`)
    T.assert(T.near(await T.posOf(DEAD), SPAWN, 2), `respawned at ${await T.posOf(DEAD)}`)
    T.assert(await rconTest('execute in minecraft:the_nether if block 10 70 10 minecraft:respawn_anchor[charges=2]'), 'anchor charge consumed while jailed')
    T.send(d, `/login ${PW}`)
    await T.expect(d, L.msgAuthenticated)
    await T.sleep(1500)
    T.assert((await T.dimOf(DEAD)) === 'minecraft:the_nether', `after login in ${await T.dimOf(DEAD)}`)
    T.assert(T.near(await T.posOf(DEAD), [10.5, 70, 10.5], 2), `after login at ${await T.posOf(DEAD)}`)
    T.assert(await rconTest('execute in minecraft:the_nether if block 10 70 10 minecraft:respawn_anchor[charges=1]'), 'anchor charge not consumed by /login respawn')
  })

  await test('/login without a respawn point: world spawn, out of blocks built over it', async () => {
    const NOBED = process.env.NOBED || 'NoBed'
    const b = await register(NOBED, '127.0.0.14', PW, { options: { respawn: false } })
    await T.rcon(`kill ${NOBED}`)
    await T.sleep(800)
    T.assert(b.health === 0, `bot not dead: ${b.health}`)
    await T.quit(b)
    // Bloques encima del spawn del mundo: teletransportar a sus coordenadas exactas lo dejaría dentro
    await T.rcon('fill -3 -60 -3 3 -57 3 minecraft:stone')
    try {
      const d = await joinOk(NOBED, '127.0.0.15', { options: { respawn: false } })
      T.assert(d.joinedDead, 'did not join dead')
      d.respawn()
      await T.sleep(2000)
      T.send(d, `/login ${PW}`)
      await T.expect(d, L.msgAuthenticated)
      await T.sleep(1500)
      T.assert((await T.dimOf(NOBED)) === 'minecraft:overworld', `after login in ${await T.dimOf(NOBED)}`)
      T.assert(await rconTest(`execute at ${NOBED} if block ~ ~ ~ minecraft:air`) && await rconTest(`execute at ${NOBED} if block ~ ~1 ~ minecraft:air`),
        `placed inside blocks at ${await T.posOf(NOBED)}`)
    } finally {
      await T.rcon('fill -3 -60 -3 3 -57 3 minecraft:air')
    }
  })

  await test('jail: falling again and again over a hole at spawn does not add up to a lethal fall after leaving the jail', async () => {
    const NAME = process.env.FALL || 'FallPit'
    const fall = () => T.rcon(`data get entity ${NAME} FallDistance`)
    const owner = await register(NAME, '127.0.0.200', PW, { options: { respawn: false } })
    await T.rcon(`tp ${NAME} 60 -60 60`)
    await T.sleep(500)
    await T.quit(owner) // deja sesión de gracia
    await T.waitGone(NAME)
    // Un hueco de tres bloques bajo el punto de la jaula: el jugador cae y vuelve al ancla sin parar
    await T.rcon('fill -1 -63 -1 1 -61 1 minecraft:air')
    try {
      const imp = await joinOk(NAME, '127.0.0.201', { options: { respawn: false } })
      await T.expect(imp, L.msgLoginRequest)
      const returned = imp.positions.length
      // Menos de 4 s: sin allow-flight, vanilla lo echa por flotar (con allow-flight=true, se
      // sumaría sin límite; FALL_WAIT para probarlo)
      await T.sleep(Number(process.env.FALL_WAIT || 3000))
      const returns = imp.positions.length - returned
      T.assert(returns > 3 && imp.connected, `control: the jail only brought the player back ${returns} times`)
      const inJail = await fall()
      console.log(`      ${returns} returns to the anchor, fall distance ${inJail}`)
      await T.quit(imp)
      await T.waitGone(NAME)
      // El dueño entra con su sesión: toca el suelo en su sitio
      const o = await joinOk(NAME, '127.0.0.200', { options: { respawn: false } })
      await T.expect(o, L.msgSessionRestored)
      await T.sleep(2000)
      T.assert(T.near(await T.posOf(NAME), [60.5, -60, 60.5]), `owner at ${await T.posOf(NAME)}`)
      T.assert(o.health === 20, `the owner took fall damage from the jail (fall distance there: ${inJail}): health ${o.health}`)
      await logout(o)
      // Y quien espera en la jaula y entra con la contraseña
      const p = await joinOk(NAME, '127.0.0.200', { options: { respawn: false } })
      await T.expect(p, L.msgLoginRequest)
      await T.sleep(2500)
      T.send(p, `/login ${PW}`)
      await T.expect(p, L.msgAuthenticated)
      await T.sleep(2000)
      T.assert(p.health === 20, `fall damage after /login: health ${p.health}`)
    } finally {
      await T.rcon('fill -1 -63 -1 1 -62 1 minecraft:dirt')
      await T.rcon('fill -1 -61 -1 1 -61 1 minecraft:grass_block')
    }
  })

  await test('jail: a player who left while falling keeps falling from there after /login, with the full fall damage', async () => {
    const NAME = process.env.FALLREAL || 'FallReal'
    const opts = { options: { respawn: false } }
    let b = await register(NAME, '127.0.0.202', PW, opts)
    await T.rcon(`tp ${NAME} 64 -44 60`)
    await T.sleep(700)
    await T.quit(b)
    await T.waitGone(NAME)
    const saved = await T.playerFile(T.offlineUUID(NAME))
    const total = saved.FallDistance + saved.Pos[1] + 60
    T.assert(saved.FallDistance > 2 && saved.Pos[1] > -59, `setup: not saved in mid-air: fallen ${saved.FallDistance}, at ${saved.Pos}`)
    b = await joinOk(NAME, '127.0.0.203', opts)
    await T.expect(b, L.msgLoginRequest)
    await T.sleep(1000)
    T.assert(b.health === 20, `hurt in the jail: ${b.health}`)
    // La más baja: en pacífico se cura sola enseguida
    let lowest = 20
    b._client.on('update_health', (p) => { lowest = Math.min(lowest, p.health) })
    T.send(b, `/login ${PW}`)
    await T.expect(b, L.msgAuthenticated)
    await T.sleep(2500)
    const expected = 20 - Math.ceil(total - 3)
    T.assert(Math.abs(lowest - expected) <= 1, `fell ${total} blocks in all, expected about ${expected} health, got ${lowest}`)
  })

  await test('jail: hits leave no damage, armour wear, fire or harmful effects; the effects the player had survive', async () => {
    const NAME = process.env.HIT || 'HitJail'
    let b = await register(NAME, '127.0.0.204')
    await T.rcon(`item replace entity ${NAME} armor.chest with minecraft:iron_chestplate`)
    await T.rcon(`effect give ${NAME} minecraft:slowness 600`)
    await T.sleep(300)
    await logout(b)
    b = await joinOk(NAME, '127.0.0.204')
    await T.expect(b, L.msgLoginRequest)
    await T.sleep(500)
    const worn = () => rconTest(`execute if data entity ${NAME} Inventory[{Slot:102b}].components."minecraft:damage"`)
    const has = (effect) => rconTest(`execute if data entity ${NAME} active_effects[{id:"minecraft:${effect}"}]`)
    const fire = async () => Number((await T.rcon(`data get entity ${NAME} Fire`)).match(/(-?\d+)s\s*$/)?.[1])
    const attack = async () => {
      await T.rcon(`damage ${NAME} 4 minecraft:mob_attack`)
      await T.sleep(700) // el golpe lo empuja
      let p = await T.posOf(NAME)
      await T.rcon(`summon minecraft:splash_potion ${p[0]} ${p[1] + 2.5} ${p[2]} {Item:{id:"minecraft:splash_potion",count:1,components:{"minecraft:potion_contents":{potion:"minecraft:poison"}}}}`)
        .then((r) => /Summoned/.test(r) ? r : T.rcon(`summon minecraft:potion ${p[0]} ${p[1] + 2.5} ${p[2]} {Item:{id:"minecraft:splash_potion",count:1,components:{"minecraft:potion_contents":{potion:"minecraft:poison"}}}}`))
      await T.sleep(1000)
      p = await T.posOf(NAME)
      await T.rcon(`summon minecraft:small_fireball ${p[0]} ${p[1] + 3} ${p[2]} {Motion:[0.0,-0.5,0.0]}`)
      await T.sleep(600)
    }
    // Vanilla no deja golpear a quien acaba de entrar (60 ticks): antes de eso no se probaría nada
    await T.sleep(3500)
    await attack()
    T.assert(b.health === 20, `took damage: ${b.health}`)
    T.assert(!(await worn()), 'the armour lost durability in the jail')
    T.assert(!(await has('poison')), 'poisoned in the jail')
    T.assert((await fire()) <= 0, `set on fire in the jail: ${await fire()}`)
    T.assert(await has('slowness'), 'the effect the player already had is gone')
    // Los buenos sí (los da, por ejemplo, un faro)
    await T.rcon(`effect give ${NAME} minecraft:haste 60`)
    T.assert(await has('haste'), 'a beneficial effect was refused in the jail')
    T.send(b, `/login ${PW}`)
    await T.expect(b, L.msgAuthenticated)
    await T.sleep(500)
    T.assert(await has('slowness') && !(await has('poison')) && (await fire()) <= 0, 'effects or fire changed at /login')
    // Control positivo: lo mismo, ya fuera de la jaula. La vida más baja: con hambre llena se recupera
    let lowest = b.health
    b._client.on('update_health', (h) => { lowest = Math.min(lowest, h.health) })
    await attack()
    const burning = await fire()
    T.assert(await worn(), 'control: the armour did not wear after /login')
    T.assert(lowest < 20, 'control: no damage after /login')
    T.assert(await has('poison'), 'control: not poisoned after /login')
    T.assert(burning > 0, `control: not on fire after /login (${burning})`)
    await T.rcon(`effect clear ${NAME}`)
    await T.rcon('fill -4 -60 -4 4 -58 4 minecraft:air replace minecraft:fire')
  })

  await test('jail: no server command suggestions nor operator feedback for a jailed operator', async () => {
    const NAME = process.env.OPJAIL || 'OpJail'
    let b = await register(NAME, '127.0.0.205')
    await T.rcon(`op ${NAME}`)
    await logout(b)
    try {
      const a = await admin()
      b = await joinOk(NAME, '127.0.0.206')
      await T.expect(b, L.msgLoginRequest)
      const answers = []
      b._client.on('tab_complete', (p) => answers.push(p))
      const FEEDBACK = /\[Admin: .*Set the time to 1234/
      const attempt = async () => {
        b.mark = b.msgs.length
        b._client.write('tab_complete', { transactionId: 5, text: '/tp ' })
        T.send(a, '/time set 1234')
        await T.expect(a, /Set the time to 1234/)
        await T.sleep(800)
      }
      await attempt()
      T.assert(answers.length === 0, `suggestions sent to a jailed player: ${JSON.stringify(answers)}`)
      T.assert(!b.msgs.some((m) => FEEDBACK.test(m)), `operator feedback sent to a jailed player: ${JSON.stringify(b.msgs)}`)
      // Control positivo: ya autenticado, recibe las dos cosas
      T.send(b, `/login ${PW}`)
      await T.expect(b, L.msgAuthenticated)
      await attempt()
      T.assert(answers.length > 0, 'control: no suggestions after /login')
      await T.expect(b, FEEDBACK)
    } finally {
      await T.rcon(`deop ${NAME}`)
    }
  })

  await test('respawn while jailed: whoever logs in later, in another join, goes to the respawn point (/login and grace session)', async () => {
    for (const [NAME, how, ip] of [[process.env.RESP1 || 'RespSess', 'session', 207], [process.env.RESP2 || 'RespLogin', 'login', 209]]) {
      const opts = { options: { respawn: false } }
      let b = await register(NAME, `127.0.0.${ip}`, PW, opts)
      await T.rcon(`spawnpoint ${NAME} 70 -60 70`)
      await T.rcon(`tp ${NAME} 80 -60 80`)
      await T.sleep(500)
      await T.rcon(`kill ${NAME}`)
      await T.sleep(800)
      T.assert(b.health === 0, `bot not dead: ${b.health}`)
      await T.quit(b)
      await T.waitGone(NAME)
      // Alguien con su nombre pulsa "Reaparecer" en la jaula y se va
      const imp = await joinOk(NAME, `127.0.0.${ip + 1}`, opts)
      T.assert(imp.joinedDead, 'did not join dead')
      imp.respawn()
      await T.sleep(1500)
      T.assert(T.near(await T.posOf(NAME), SPAWN, 2), `respawned in the jail at ${await T.posOf(NAME)}`)
      await T.quit(imp)
      await T.waitGone(NAME)
      if (how === 'session') {
        b = await joinOk(NAME, `127.0.0.${ip}`, opts)
        await T.expect(b, L.msgSessionRestored)
      } else {
        b = await joinOk(NAME, `127.0.0.${ip + 1}`, opts)
        await T.expect(b, L.msgLoginRequest)
        T.send(b, `/login ${PW}`)
        await T.expect(b, L.msgAuthenticated)
      }
      await T.sleep(1000)
      T.assert(T.near(await T.posOf(NAME), [70.5, -60, 70.5], 2), `${how}: at ${await T.posOf(NAME)}, not at the respawn point`)
      // Solo una vez: la siguiente entrada lo deja donde estaba
      await T.rcon(`tp ${NAME} 90 -60 90`)
      await T.sleep(500)
      await logout(b)
      await T.sleep(1100)
      b = await login(NAME, `127.0.0.${ip}`)
      await T.sleep(500)
      T.assert(T.near(await T.posOf(NAME), [90.5, -60, 90.5]), `${how}: next join at ${await T.posOf(NAME)}`)
      await T.quit(b)
    }
  })

  // ========== Bloqueo por intentos ==========
  await test('lockout: survives reconnect and case variants, other IP unaffected, resetpass clears it', async () => {
    await T.setConfig({ loginCooldownMs: 200 })
    try {
      let b = await register('Lock', '127.0.0.20')
      await logout(b)
      b = await joinOk('Lock', '127.0.0.20')
      for (let i = 1; i <= 4; i++) {
        T.send(b, '/login bad' + i)
        await T.expect(b, new RegExp(`\\(${i}/5`))
        await T.sleep(250)
      }
      T.send(b, '/login bad5')
      await T.expectKick(b, L.errMaxAttempts)
      b = await joinOk('Lock', '127.0.0.20')
      T.send(b, `/login ${PW}`)
      await T.expectKick(b, L.errMaxAttempts)
      b = await joinOk('LOCK', '127.0.0.20')
      T.send(b, `/login ${PW}`)
      await T.expectKick(b, L.errMaxAttempts)
      b = await joinOk('Lock', '127.0.0.21')
      T.send(b, `/login ${PW}`)
      await T.expect(b, L.msgAuthenticated)
      await T.quit(b)
      await adminCmd('/directauth resetpass Lock newpass1', T.re(L.msgAdminResetSuccess))
      b = await joinOk('Lock', '127.0.0.20')
      T.send(b, '/login newpass1')
      await T.expect(b, L.msgAuthenticated)
    } finally {
      await T.setConfig({ loginCooldownMs: 1000 })
    }
  })

  await test('lockout: failures accumulate across reconnects and expire after loginLockoutSeconds', async () => {
    await T.setConfig({ loginCooldownMs: 200, loginLockoutSeconds: 3 })
    try {
      let b = await register('Lock2', '127.0.0.22')
      await logout(b)
      b = await joinOk('Lock2', '127.0.0.22')
      T.send(b, '/login bad1'); await T.expect(b, /\(1\/5/); await T.sleep(250)
      T.send(b, '/login bad2'); await T.expect(b, /\(2\/5/)
      await T.quit(b)
      b = await joinOk('Lock2', '127.0.0.22')
      T.send(b, '/login bad3'); await T.expect(b, /\(3\/5/); await T.sleep(250)
      T.send(b, '/login bad4'); await T.expect(b, /\(4\/5/); await T.sleep(250)
      T.send(b, '/login bad5'); await T.expectKick(b, L.errMaxAttempts)
      b = await joinOk('Lock2', '127.0.0.22')
      T.send(b, `/login ${PW}`); await T.expectKick(b, L.errMaxAttempts)
      await T.sleep(3500)
      b = await joinOk('Lock2', '127.0.0.22')
      T.send(b, `/login ${PW}`); await T.expect(b, L.msgAuthenticated)
    } finally {
      await T.setConfig({ loginCooldownMs: 1000, loginLockoutSeconds: 300 })
    }
  })

  // ========== Sesiones ==========
  await test('grace session: restored from same IP, not from another, other IP does not delete it; position restored', async () => {
    let b = await register('Grace', '127.0.0.30')
    await T.rcon('tp Grace 25 -60 25')
    await T.sleep(500)
    await T.quit(b)
    b = await joinOk('Grace', '127.0.0.30')
    await T.expect(b, L.msgSessionRestored)
    T.assert(T.near(await T.posOf('Grace'), [25.5, -60, 25.5]), `restored at ${await T.posOf('Grace')}`)
    await T.quit(b)
    b = await joinOk('Grace', '127.0.0.31')
    await T.expect(b, L.msgLoginRequest)
    await T.sleep(500)
    T.assert(T.near(await T.posOf('Grace'), SPAWN), 'impostor not at spawn')
    await T.quit(b)
    b = await joinOk('Grace', '127.0.0.30')
    await T.expect(b, L.msgSessionRestored)
    await T.sleep(500)
    T.assert(T.near(await T.posOf('Grace'), [25.5, -60, 25.5]), `owner position not restored after impostor: ${await T.posOf('Grace')}`)
  })

  await test('grace session: another account given the same UUID does not inherit it, and the owner keeps it', async () => {
    const A = process.env.GRACE_A || 'GraceA'
    const B = process.env.GRACE_B || 'GraceB'
    const IP = '127.0.0.190'
    let b = await register(B, '127.0.0.191')
    await logout(b)
    const a = await register(A, IP)
    await T.quit(a) // deja sesión de gracia
    await T.waitGone(A)
    // B pasa a jugar con la UUID de A (la de su nombre: la cuenta de A no la tiene guardada)
    const out = await T.rcon(`directauth uuid ${B} ${T.offlineUUID(A)}`)
    T.assert(T.re(L.msgAdminUuidChanged).test(out), `uuid not set: ${out}`)
    b = await joinOk(B, IP)
    T.assert(b._client.uuid === T.offlineUUID(A), `joined as ${b._client.uuid}`)
    await T.expect(b, L.msgLoginRequest)
    await T.expectNo(b, L.msgSessionRestored, 500)
    await T.quit(b)
    await T.waitGone(B)
    // La sesión no se borró: sigue siendo de A, que puede volver cuando B deja su jugador
    const refused = await T.join(A, IP)
    await T.expectKick(refused, L.errCharacterTaken)
    const back = await T.rcon(`directauth uuid ${B} offline`)
    T.assert(T.re(L.msgAdminUuidChanged).test(back), `uuid not set: ${back}`)
    const a2 = await joinOk(A, IP)
    await T.expect(a2, L.msgSessionRestored)
  })

  await test('changepassword: confirm flow, kicks other case variants, keeps online mode columns', async () => {
    const v = await register('Vic', '127.0.0.32')
    const v2 = await joinOk('VIC', '127.0.0.33')
    T.send(v2, `/login ${PW}`)
    await T.expect(v2, L.msgAuthenticated)
    T.send(v, '/changepassword wrongpw newpass2')
    await T.expect(v, L.errOldPasswordWrong)
    T.send(v, `/changepassword ${PW} newpass2`)
    await T.expect(v, L.msgConfirmRequest)
    const before = T.user('Vic').passwordHash
    T.send(v, '/directauth confirm')
    await T.expect(v, L.msgPasswordChanged)
    await T.expectKick(v2, L.msgPasswordChangedElsewhere)
    await T.expectConnected(v, 500)
    const u = T.user('Vic')
    T.assert(u.passwordHash !== before, 'hash not changed')
    await T.quit(v)
    // La sesión de gracia de Vic (misma IP) sigue valiendo para él
    const v3 = await login('Vic', '127.0.0.32', 'newpass2')
    await T.quit(v3)
    const v4 = await joinOk('vic', '127.0.0.34')
    T.send(v4, `/login ${PW}`)
    await T.expect(v4, L.errWrongPassword)
  })

  await test('admin resetpass: invalidates grace sessions and kicks all variants', async () => {
    let r = await register('Rst', '127.0.0.35')
    await T.quit(r) // deja sesión de gracia
    await adminCmd('/directauth resetpass Rst pw22', T.re(L.msgAdminResetSuccess))
    r = await joinOk('Rst', '127.0.0.35')
    await T.expect(r, L.msgLoginRequest)
    T.send(r, '/login pw22')
    await T.expect(r, L.msgAuthenticated)
    const r2 = await joinOk('RST', '127.0.0.36')
    await adminCmd('/directauth resetpass Rst pw33', T.re(L.msgAdminResetSuccess))
    await T.expectKick(r, L.msgAdminPasswordResetKick)
    await T.expectKick(r2, L.msgAdminPasswordResetKick)
    await adminCmd('/directauth resetpass NoSuchUser pw33', T.re(L.errAdminUserNotFound))
  })

  await test('admin unregister and self unregister', async () => {
    const d = await register('Del', '127.0.0.37')
    await adminCmd('/directauth unregister Del', T.re(L.msgAdminUnregisterSuccess))
    await T.expectKick(d, L.msgAccountDeleted)
    T.assert(!T.user('Del'), 'row still present')
    const d2 = await joinOk('Del', '127.0.0.37')
    await T.expect(d2, L.msgWelcome)
    await T.quit(d2)

    const u = await register('Unreg', '127.0.0.38')
    T.send(u, '/unregister wrongpw')
    await T.expect(u, L.errWrongPasswordSimple)
    T.send(u, `/unregister ${PW}`)
    await T.expect(u, L.msgConfirmRequest)
    T.send(u, '/directauth confirm')
    await T.expectKick(u, L.msgAccountDeleted)
    T.assert(!T.user('Unreg'), 'row still present')
  })

  // ========== Verificación en dos pasos ==========
  await test('2fa: setup shows a client-only QR map and the key; a wrong code changes nothing, the right one enables it', async () => {
    const b = await register('TfaSet', '127.0.0.150')
    const maps = []; const slots = []
    b._client.on('map', (p) => maps.push(p))
    b._client.on('set_slot', (p) => slots.push(p))
    T.send(b, '/2fa')
    await T.expect(b, L.msgTwoFactorScanTypeCode)
    const secret = await T.expectSecret(b)
    await T.sleep(300)
    // Dos líneas cortas: más tapan la parte de abajo del mapa
    T.assert(chatLines(b).length === 2, `setup sent ${chatLines(b).length} chat lines: ${JSON.stringify(chatLines(b))}`)
    // El mapa solo existe en el cliente: el servidor no tiene ningún mapa en su inventario
    const mapId = b.registry.itemsByName.filled_map.id
    T.assert(maps.some((p) => p.itemDamage < 0), `no client-only map data received: ${JSON.stringify(maps.map((p) => p.itemDamage))}`)
    // Contenedor -2 (el inventario del jugador): minecraft-data lo decodifica como u8, es decir 254
    T.assert(slots.some((p) => (p.windowId === -2 || p.windowId === 254) && p.item && p.item.itemId === mapId), 'map not put in the hand of the client')
    T.assert(await T.countItem('TfaSet', 'minecraft:filled_map') === 0, 'a real map was given to the player')
    // /2fa otra vez enseña el mismo secreto (el QR ya escaneado sigue valiendo)
    T.send(b, '/2fa')
    const again = await T.expectSecret(b)
    T.assert(again === secret, 'a second /2fa changed the secret')
    T.send(b, `/2fa ${wrongCode(secret)}`)
    await T.expect(b, L.errTwoFactorWrongCodeSimple)
    T.assert(T.user('TfaSet').totpSecret == null, 'enabled with a wrong code')
    T.send(b, '/2fa 12ab')
    await T.expect(b, L.errTwoFactorCodeFormat)
    T.send(b, `/2fa ${await nextCode(secret)}`)
    await T.expect(b, L.msgTwoFactorEnabled)
    T.assert(T.user('TfaSet').totpSecret === secret, 'secret not stored')
    T.send(b, '/2fa')
    await T.expect(b, L.msgTwoFactorStatusOn)
  })

  await test('2fa: in creative, the QR map sent back by the client is not stored nor dropped', async () => {
    const NAME = process.env.TFACR || 'TfaCreative'
    const b = await register(NAME, '127.0.0.211')
    await T.rcon(`gamemode creative ${NAME}`)
    await T.rcon('kill @e[type=item]')
    const mapId = b.registry.itemsByName.filled_map.id
    let map = null; let resent = 0
    b._client.on('set_slot', (p) => { if (p.item && p.item.itemId === mapId) map = p.item })
    b._client.on('window_items', () => resent++)
    T.send(b, '/2fa')
    await T.expectSecret(b)
    await T.sleep(300)
    T.assert(map, 'no map received')
    const before = resent
    b._client.write('set_creative_slot', { slot: 40, item: map })
    b._client.write('set_creative_slot', { slot: -1, item: map })
    await T.sleep(600)
    T.assert(await T.countItem(NAME, 'minecraft:filled_map') === 0, 'the QR map became a real item')
    T.assert(!(await rconTest('execute if entity @e[type=item]')), 'the QR map was dropped in the world')
    T.assert(resent > before, 'the real inventory was not sent back')
    // Control positivo: otro objeto sí
    const Item = require('prismarine-item')('1.21.1')
    b._client.write('set_creative_slot', { slot: 40, item: Item.toNotch(new Item(b.registry.itemsByName.diamond_block.id, 3)) })
    await T.sleep(500)
    T.assert(await T.countItem(NAME, 'minecraft:diamond_block') === 3, 'control: creative slot did nothing')
    await T.rcon(`gamemode survival ${NAME}`)
  })

  await test('2fa: turning it on kicks the other connections of the account and drops its grace sessions, not whoever turned it on', async () => {
    const [A, B, C] = process.env.TFAREV ? [process.env.TFAREV + 'x', process.env.TFAREV + 'X', process.env.TFAREV.toUpperCase() + 'X'] : ['TfaRev', 'TFAREV', 'tfarev']
    const a = await register(A, '127.0.0.212')
    const other = await login(B, '127.0.0.213')
    let left = await login(C, '127.0.0.214')
    await T.quit(left)
    await T.waitGone(C)
    // Control: esa sesión de gracia vale antes de activarla
    left = await joinOk(C, '127.0.0.214')
    await T.expect(left, L.msgSessionRestored)
    await T.quit(left)
    await T.waitGone(C)
    const secret = await enable2fa(a)
    await T.expectKick(other, L.msgTwoFactorSetupRaceKick)
    await T.expectConnected(a, 500)
    T.send(a, '/me still_here')
    await T.expect(a, /still_here/)
    left = await joinOk(C, '127.0.0.214')
    await T.expect(left, L.msgLoginRequest)
    await T.expectNo(left, L.msgSessionRestored, 300)
    await T.quit(left)
    // La sesión de quien la activó es de después: sigue valiendo
    await T.quit(a)
    await T.waitGone(A)
    const back = await joinOk(A, '127.0.0.212')
    await T.expect(back, L.msgSessionRestored)
    T.assert(T.user(A).totpSecret === secret, 'secret not stored')
  })

  await test('2fa: no player chat while the QR is on screen; it comes back after switching hotbar slot or confirming', async () => {
    const b = await register('TfaQrChat', '127.0.0.178')
    const other = await register('TfaQrTalk', '127.0.0.179')
    const say = async (text) => { b.mark = b.msgs.length; T.send(other, text); await T.expect(other, new RegExp(text)) }
    b.setQuickBarSlot(0)
    await T.sleep(200)
    // Control: sin QR le llega
    await say('qr_before')
    await T.expect(b, /qr_before/)
    T.send(b, '/2fa')
    const secret = await T.expectSecret(b)
    await say('qr_hidden_chat')
    T.send(other, '/msg TfaQrChat qr_hidden_msg')
    await T.expectNo(b, /qr_hidden_/, 800)
    // Cambiar de ranura aparta el mapa: vuelve el chat
    b.setQuickBarSlot(1)
    await T.sleep(300)
    await say('qr_after_slot')
    await T.expect(b, /qr_after_slot/)
    // /2fa otra vez lo vuelve a enseñar (en la ranura de ahora) y a silenciar; confirmar lo termina
    T.send(b, '/2fa')
    await T.expectSecret(b)
    await say('qr_hidden_again')
    await T.expectNo(b, /qr_hidden_again/, 800)
    T.send(b, `/2fa ${await nextCode(secret)}`)
    await T.expect(b, L.msgTwoFactorEnabled)
    await say('qr_after_confirm')
    await T.expect(b, /qr_after_confirm/)
    await T.quit(other)
  })

  await test('2fa: during setup a code typed in the chat counts as /2fa <code> and reaches nobody; other chat still goes out', async () => {
    const b = await register('TfaChatCode', '127.0.0.182')
    const other = await register('TfaChatSeen', '127.0.0.183')
    const CODE_RX = /\d{3} ?\d{3}/
    const say = async (text) => { other.mark = other.msgs.length; T.send(b, text); await T.expect(other, new RegExp(text)) }
    // Control: sin configuración pendiente, el chat le llega al otro
    await say('chat_before_setup')
    T.send(b, '/2fa')
    const secret = await T.expectSecret(b)
    await T.rcon('datest clear')
    other.mark = other.msgs.length
    // Lo que no es un código sale como siempre, aunque esté configurándola
    await say('not_a_code_during_setup')
    // Código incorrecto: lo mismo que /2fa <código> (no se activa) y no le llega a nadie
    const from = b.msgs.length
    T.send(b, wrongCode(secret))
    await T.expect(b, L.errTwoFactorWrongCodeSimple)
    T.assert(T.user('TfaChatCode').totpSecret == null, 'enabled with a wrong code typed in the chat')
    // El correcto, con un espacio en medio como lo enseñan algunas apps
    const code = await nextCode(secret)
    T.send(b, `${code.slice(0, 3)} ${code.slice(3)}`)
    await T.expect(b, L.msgTwoFactorEnabled)
    T.assert(T.user('TfaChatCode').totpSecret === secret, 'secret not stored')
    await T.expectNo(other, CODE_RX, 800)
    // Ni respuestas de la jaula ni su propio mensaje de vuelta
    T.assert(!b.msgs.slice(from).some((m) => T.re(L.msgUseCommands).test(m) || CODE_RX.test(m)), `unexpected reply: ${JSON.stringify(b.msgs.slice(from))}`)
    T.assert(!(await T.datestLog('TfaChatCode')).some((e) => e.startsWith('chat:') && CODE_RX.test(e)), 'a mod saw a code typed in the chat')
    // Ya configurada: 6 cifras en el chat vuelven a ser chat normal
    await say('654 321')
    await T.quit(other)
  })

  await test('jail: a jailed player receives neither player chat nor /msg; after /login both arrive', async () => {
    let b = await register('ChatJailed', '127.0.0.180')
    await logout(b)
    const other = await register('ChatTalker', '127.0.0.181')
    b = await joinOk('ChatJailed', '127.0.0.180')
    await T.expect(b, L.msgLoginRequest)
    b.mark = b.msgs.length
    T.send(other, 'jail_public_1')
    await T.expect(other, /jail_public_1/)
    T.send(other, '/msg ChatJailed jail_private_1')
    // Lo que ve quien lo envía (vanilla no le dice que no se entregó)
    console.log(`    /msg sender saw: ${JSON.stringify(await T.expect(other, /jail_private_1/))}`)
    await T.expectNo(b, /jail_p/, 800)
    // Control: ya autenticado, le llega todo
    T.send(b, `/login ${PW}`)
    await T.expect(b, L.msgAuthenticated)
    b.mark = b.msgs.length
    T.send(other, 'jail_public_2')
    T.send(other, '/msg ChatJailed jail_private_2')
    await T.expect(b, /jail_public_2/)
    await T.expect(b, /jail_private_2/)
  })

  await test('2fa: after the password the player stays jailed until the code; wrong codes count, a used code is rejected, a code in the chat logs in', async () => {
    let b = await register('TfaLog', '127.0.0.151')
    const secret = await enable2fa(b)
    await logout(b)
    b = await joinOk('TfaLog', '127.0.0.151')
    await T.expect(b, L.msgLoginRequest)
    T.send(b, `/login ${PW}`)
    await T.expect(b, L.msgTwoFactorCodeRequest)
    // Sigue en la jaula: comandos fuera de la lista blanca y chat bloqueados
    T.send(b, '/me jailed_still')
    await T.expect(b, L.msgUseCommands)
    T.send(b, 'not a code')
    await T.expect(b, L.msgUseCommands)
    await T.sleep(1100)
    T.send(b, `/2fa ${wrongCode(secret)}`)
    T.assert(/\(1\/5/.test(await T.expect(b, L.errTwoFactorWrongCode)), 'code failures not counted')
    await T.sleep(1100)
    T.send(b, '/2fa 12ab')
    await T.expect(b, L.errTwoFactorCodeFormat)
    await T.sleep(1100)
    // El código escrito tal cual en el chat (con un espacio en medio, como lo enseñan algunas apps)
    const code = await nextCode(secret)
    T.send(b, `${code.slice(0, 3)} ${code.slice(3)}`)
    await T.expect(b, L.msgAuthenticated)
    // Control positivo: ya fuera de la jaula
    T.send(b, '/me free_now')
    await T.expect(b, /free_now/)
    await logout(b)
    // El mismo código no vale dos veces (el código de antes inició el cooldown de loginCooldownMs)
    await T.sleep(1100)
    b = await joinOk('TfaLog', '127.0.0.151')
    T.send(b, `/login ${PW}`)
    await T.expect(b, L.msgTwoFactorCodeRequest)
    await T.sleep(1100)
    T.send(b, `/2fa ${code}`)
    await T.expect(b, L.errTwoFactorCodeUsed)
    await T.sleep(1100)
    T.send(b, `/2fa ${await nextCode(secret)}`)
    await T.expect(b, L.msgAuthenticated)
  })

  await test('2fa: the right password does not reset code failures; five wrong codes lock the account out', async () => {
    await T.setConfig({ loginCooldownMs: 200 })
    try {
      let b = await register('TfaLock', '127.0.0.152')
      const secret = await enable2fa(b)
      await logout(b)
      b = await joinOk('TfaLock', '127.0.0.152')
      T.send(b, `/login ${PW}`); await T.expect(b, L.msgTwoFactorCodeRequest); await T.sleep(250)
      T.send(b, `/2fa ${wrongCode(secret)}`); await T.expect(b, /\(1\/5/); await T.sleep(250)
      T.send(b, `/2fa ${wrongCode(secret)}`); await T.expect(b, /\(2\/5/)
      await T.quit(b)
      // Cooldown de loginCooldownMs desde el código anterior: en Fabric salir y volver a entrar
      // puede tardar menos
      await T.sleep(250)
      b = await joinOk('TfaLock', '127.0.0.152')
      T.send(b, `/login ${PW}`); await T.expect(b, L.msgTwoFactorCodeRequest); await T.sleep(250)
      T.send(b, `/2fa ${wrongCode(secret)}`); await T.expect(b, /\(3\/5/); await T.sleep(250)
      T.send(b, `/2fa ${wrongCode(secret)}`); await T.expect(b, /\(4\/5/); await T.sleep(250)
      T.send(b, `/2fa ${wrongCode(secret)}`); await T.expectKick(b, L.errMaxAttempts)
      b = await joinOk('TfaLock', '127.0.0.152')
      T.send(b, `/login ${PW}`); await T.expectKick(b, L.errMaxAttempts)
    } finally {
      await T.setConfig({ loginCooldownMs: 1000 })
    }
  })

  await test('2fa: right password without the code warns the owner once at the next login', async () => {
    let b = await register('TfaMiss', '127.0.0.153')
    const secret = await enable2fa(b)
    await logout(b)
    // Alguien con la contraseña, desde otra IP, que no tiene el código
    b = await joinOk('TfaMiss', '127.0.0.154')
    T.send(b, `/login ${PW}`)
    await T.expect(b, L.msgTwoFactorCodeRequest)
    await T.quit(b)
    await T.waitGone('TfaMiss')
    await T.sleep(300)
    T.assert(T.user('TfaMiss').totpMissedAt != null, 'missed code not recorded')
    b = await login2fa('TfaMiss', '127.0.0.153', secret)
    await T.expect(b, L.msgTwoFactorMissed)
    await T.sleep(300)
    T.assert(T.user('TfaMiss').totpMissedAt == null, 'missed code not cleared after the warning')
    await logout(b)
    await T.sleep(1100) // cooldown de loginCooldownMs desde el código anterior
    b = await login2fa('TfaMiss', '127.0.0.153', secret)
    await T.expectNo(b, L.msgTwoFactorMissed, 800)
  })

  await test('2fa: a grace session restored after a missed code warns the owner once', async () => {
    let b = await register('TfaMissGr', '127.0.0.163')
    await enable2fa(b)
    // Sale sin /logout: le queda la sesión de gracia en esta IP
    await T.quit(b)
    await T.waitGone('TfaMissGr')
    // Alguien con la contraseña, desde otra IP, que no tiene el código
    b = await joinOk('TfaMissGr', '127.0.0.164')
    T.send(b, `/login ${PW}`)
    await T.expect(b, L.msgTwoFactorCodeRequest)
    await T.quit(b)
    await T.waitGone('TfaMissGr')
    await T.sleep(300)
    T.assert(T.user('TfaMissGr').totpMissedAt != null, 'missed code not recorded')
    // El dueño vuelve desde su IP: recupera la sesión sin contraseña ni código, pero se le avisa
    b = await joinOk('TfaMissGr', '127.0.0.163')
    await T.expect(b, L.msgSessionRestored)
    await T.expect(b, L.msgTwoFactorMissed)
    await T.sleep(300)
    T.assert(T.user('TfaMissGr').totpMissedAt == null, 'missed code not cleared after the warning')
    await T.quit(b)
    await T.waitGone('TfaMissGr')
    b = await joinOk('TfaMissGr', '127.0.0.163')
    await T.expect(b, L.msgSessionRestored)
    await T.expectNo(b, L.msgTwoFactorMissed, 800)
  })

  await test('2fa: the owner whose join kicks an intruder who owed the code is warned in that same join', async () => {
    const NAME = process.env.TFAKICK || 'TfaMissKick'
    let b = await register(NAME, '127.0.0.215')
    await enable2fa(b)
    await T.quit(b) // deja sesión de gracia
    await T.waitGone(NAME)
    const imp = await joinOk(NAME, '127.0.0.216')
    T.send(imp, `/login ${PW}`)
    await T.expect(imp, L.msgTwoFactorCodeRequest)
    // El dueño entra con el intruso aún conectado: lo echa al entrar
    b = await joinOk(NAME, '127.0.0.215')
    await T.expectKick(imp, /.*/)
    await T.expect(b, L.msgSessionRestored)
    await T.expect(b, L.msgTwoFactorMissed)
    await T.sleep(300)
    T.assert(T.user(NAME).totpMissedAt == null, 'missed code not cleared after the warning')
  })

  await test('2fa: a grace session skips the code; another IP is asked for it', async () => {
    let b = await register('TfaGrace', '127.0.0.155')
    const secret = await enable2fa(b)
    await T.quit(b)
    b = await joinOk('TfaGrace', '127.0.0.155')
    await T.expect(b, L.msgSessionRestored)
    await T.quit(b)
    b = await joinOk('TfaGrace', '127.0.0.156')
    T.send(b, `/login ${PW}`)
    await T.expect(b, L.msgTwoFactorCodeRequest)
    await T.sleep(1100)
    T.send(b, `/2fa ${await nextCode(secret)}`)
    await T.expect(b, L.msgAuthenticated)
  })

  await test('2fa: twoFactorTrustIpDays skips the code only from the IP where it was entered', async () => {
    await T.setConfig({ twoFactorTrustIpDays: 1 })
    try {
      let b = await register('TfaTrust', '127.0.0.157')
      // Activarla ya demuestra que tiene la app desde esta IP: no se le pide aquí
      const secret = await enable2fa(b)
      await logout(b)
      b = await joinOk('TfaTrust', '127.0.0.157')
      T.send(b, `/login ${PW}`)
      await T.expect(b, L.msgAuthenticated)
      await logout(b)
      // Desde otra IP sí; al introducirlo, la confiable pasa a ser esa (solo se guarda la última)
      b = await joinOk('TfaTrust', '127.0.0.158')
      T.send(b, `/login ${PW}`)
      await T.expect(b, L.msgTwoFactorCodeRequest)
      await T.sleep(1100)
      T.send(b, `/2fa ${await nextCode(secret)}`)
      await T.expect(b, L.msgAuthenticated)
      await logout(b)
      await T.sleep(1100)
      b = await joinOk('TfaTrust', '127.0.0.158')
      T.send(b, `/login ${PW}`)
      await T.expect(b, L.msgAuthenticated)
      await logout(b)
      // Desactivado por el admin: vuelve a pedirse también desde la IP confiable
      await T.setConfig({ twoFactorTrustIpDays: 0 })
      await T.sleep(1100)
      b = await joinOk('TfaTrust', '127.0.0.158')
      T.send(b, `/login ${PW}`)
      await T.expect(b, L.msgTwoFactorCodeRequest)
      await T.sleep(1100)
      T.send(b, `/2fa ${await nextCode(secret)}`)
      await T.expect(b, L.msgAuthenticated)
    } finally {
      await T.setConfig({ twoFactorTrustIpDays: 0 })
    }
  })

  await test('2fa: /changepassword and /unregister need a code in /directauth confirm; /2fa off needs one too', async () => {
    const b = await register('TfaStep', '127.0.0.159')
    const secret = await enable2fa(b)
    T.send(b, `/changepassword ${PW} newpass9`)
    await T.expect(b, L.msgConfirmCodeRequest)
    const before = T.user('TfaStep').passwordHash
    T.send(b, `/directauth confirm ${wrongCode(secret)}`)
    await T.expect(b, L.errTwoFactorWrongCodeSimple)
    // Un código incorrecto anula la confirmación: hay que volver a empezar
    T.send(b, `/directauth confirm ${wrongCode(secret)}`)
    await T.expect(b, L.errNoPendingAction)
    T.assert(T.user('TfaStep').passwordHash === before, 'password changed with a wrong code')
    // Los códigos de confirmación comparten cooldown y bloqueo con el login (por cuenta e IP)
    T.send(b, `/changepassword ${PW} newpass9`)
    await T.expect(b, L.msgConfirmCodeRequest)
    await T.sleep(1100)
    T.send(b, `/directauth confirm ${await nextCode(secret)}`)
    await T.expect(b, L.msgPasswordChanged)
    T.assert(T.user('TfaStep').passwordHash !== before, 'password not changed')
    T.send(b, '/unregister newpass9')
    await T.expect(b, L.msgConfirmCodeRequest)
    await T.sleep(1100)
    T.send(b, `/directauth confirm ${wrongCode(secret)}`)
    await T.expect(b, L.errTwoFactorWrongCodeSimple)
    T.assert(T.user('TfaStep'), 'account deleted with a wrong code')
    // /2fa off: los fallos cuentan (quien entró sin código no puede probar códigos sin límite)
    await T.sleep(1100)
    T.send(b, `/2fa off ${wrongCode(secret)}`)
    // 2: el /unregister fallido y este (el cambio de contraseña confirmado puso el contador a 0)
    T.assert(/\(2\/5/.test(await T.expect(b, L.errTwoFactorWrongCode)), '/2fa off failures not counted')
    T.send(b, `/2fa off ${wrongCode(secret)}`)
    await T.expect(b, L.errCooldown)
    await T.sleep(1100)
    T.send(b, `/2fa off ${await nextCode(secret)}`)
    await T.expect(b, L.msgTwoFactorDisabled)
    T.assert(T.user('TfaStep').totpSecret == null, 'secret still stored')
    T.send(b, '/2fa off 123456')
    await T.expect(b, L.errTwoFactorNotEnabled)
    // Sin 2FA, la confirmación vuelve a ser la de siempre
    T.send(b, '/unregister newpass9')
    await T.expect(b, L.msgConfirmRequest)
  })

  await test('2fa: admin shows and turns off two-step verification over RCON', async () => {
    const b = await register('TfaAdm', '127.0.0.160')
    await enable2fa(b)
    T.assert(T.re(L.errAdminUsage2fa).test(await T.rcon('directauth 2fa')), 'no usage hint')
    T.assert(T.re(L.msgAdmin2faOn).test(await T.rcon('directauth 2fa TfaAdm')), 'status not shown as on')
    b.mark = b.msgs.length
    T.assert(T.re(L.msgAdmin2faDisabled).test(await T.rcon('directauth 2fa TfaAdm off')), 'not disabled')
    await T.expect(b, L.msgTwoFactorDisabledByAdmin)
    T.assert(T.user('TfaAdm').totpSecret == null, 'secret still stored')
    T.assert(T.re(L.msgAdmin2faOff).test(await T.rcon('directauth 2fa TfaAdm')), 'status not shown as off')
    T.assert(T.re(L.errAdminUserNotFound).test(await T.rcon('directauth 2fa NoSuchUser')), 'unknown user not reported')
    await logout(b)
    const again = await login('TfaAdm', '127.0.0.160')
    await T.quit(again)
  })

  await test('2fa: operators get a reminder; with twoFactor "ops" an operator without it stays in the jail until /2fa', async () => {
    let b = await register('TfaOp', '127.0.0.161')
    await T.rcon('op TfaOp')
    let other = await register('TfaNoOp', '127.0.0.162')
    await logout(other)
    try {
      await logout(b)
      b = await login('TfaOp', '127.0.0.161')
      await T.expect(b, L.msgOpNoTwoFactor)
      T.send(b, '/time set 1000')
      await T.expect(b, /Set the time to 1000/)
      await logout(b)
      await T.setConfig({ twoFactor: 'ops' })

      // A quien no es op no le afecta
      other = await login('TfaNoOp', '127.0.0.162')
      await T.expectNo(other, L.msgTwoFactorScanRequiredOps, 500)
      T.send(other, '/me free_noop')
      await T.expect(other, /free_noop/)
      await T.quit(other)

      // El op sin ella: tras la contraseña, a la jaula con el QR hasta activarla
      await T.sleep(1100) // cooldown de loginCooldownMs desde el /login anterior
      b = await joinOk('TfaOp', '127.0.0.161')
      await T.expect(b, L.msgLoginRequest)
      T.send(b, `/login ${PW}`)
      await T.expect(b, L.msgTwoFactorScanRequiredOps)
      const secret = await T.expectSecret(b)
      await T.expectNo(b, L.msgAuthenticated, 300)
      T.send(b, '/time set 2000')
      await T.expect(b, L.msgUseCommands)
      T.send(b, '/me jailed_op')
      await T.expect(b, L.msgUseCommands)
      T.send(b, `/2fa ${await nextCode(secret)}`)
      await T.expect(b, L.msgTwoFactorEnabled)
      await T.expect(b, L.msgAuthenticated)
      // Control: ya fuera de la jaula, con sus permisos de op
      T.send(b, '/time set 3000')
      await T.expect(b, /Set the time to 3000/)
      // Es obligatoria para él: no puede quitársela (se rechaza antes de mirar el código)
      T.send(b, '/2fa off 123456')
      await T.expect(b, L.errTwoFactorRequiredOnServer)
      await logout(b)

      // Con ella, solo se le pide el código, como a cualquiera
      await T.sleep(1100)
      b = await login2fa('TfaOp', '127.0.0.161', secret)
      await T.expectNo(b, L.msgTwoFactorScanRequiredOps, 300)
      T.send(b, '/time set 4000')
      await T.expect(b, /Set the time to 4000/)
    } finally {
      await T.setConfig({ twoFactor: 'optional' })
      await T.rcon('deop TfaOp')
    }
  })

  // Cuenta en Modo Online sin pasar por /online (que consultaría a la API real de Mojang): se
  // registra offline y se marca como premium en la base de datos, conservando su UUID
  async function makePremium (name, ip, onlineUUID) {
    const b = await register(name, ip)
    await logout(b)
    T.db('UPDATE users SET isPremium = 1, onlineUUID = ?, playerUUID = ? WHERE username = ?',
      [onlineUUID, T.offlineUUID(name), name.toLowerCase()], { write: true })
    await T.premium(name, onlineUUID)
  }

  await test('2fa: an Online Mode account can enable it; a Mojang join then asks only the code, and a grace session skips it', async () => {
    const NAME = 'TfaPrem'
    await makePremium(NAME, '127.0.0.170', '00000000-0000-4000-8000-0000000002fa')
    try {
      let b = await joinOk(NAME, '127.0.0.170')
      await T.expect(b, L.msgAutoLogin)
      const secret = await enable2fa(b)
      await logout(b)
      // Mojang lo confirma, pero falta el código: sigue en la jaula, sin pedirle contraseña
      b = await joinOk(NAME, '127.0.0.170')
      await T.expect(b, L.msgTwoFactorCodeRequest)
      await T.expectNo(b, L.msgAutoLogin, 500)
      T.send(b, '/me jailed_premium')
      await T.expect(b, L.msgUseCommands)
      T.send(b, `/2fa ${wrongCode(secret)}`)
      T.assert(/\(1\/5/.test(await T.expect(b, L.errTwoFactorWrongCode)), 'code failures not counted')
      await T.sleep(1100)
      T.send(b, `/2fa ${await nextCode(secret)}`)
      await T.expect(b, L.msgAutoLogin)
      T.send(b, '/me free_premium')
      await T.expect(b, /free_premium/)
      // Sesión de gracia: ni código
      await T.quit(b)
      await T.waitGone(NAME)
      b = await joinOk(NAME, '127.0.0.170')
      await T.expect(b, L.msgSessionRestored)
      await logout(b)
      // Mojang confirma la cuenta desde otra IP, pero nadie escribe el código (sesión robada):
      // aviso específico al dueño en su siguiente entrada
      b = await joinOk(NAME, '127.0.0.171')
      await T.expect(b, L.msgTwoFactorCodeRequest)
      await T.quit(b)
      await T.waitGone(NAME)
      await T.sleep(300)
      T.assert(T.user(NAME).totpMissedAt != null, 'missed code not recorded for a Mojang join')
      b = await joinOk(NAME, '127.0.0.170')
      await T.expect(b, L.msgTwoFactorCodeRequest)
      await T.sleep(1100)
      T.send(b, `/2fa ${await nextCode(secret)}`)
      await T.expect(b, L.msgAutoLogin)
      await T.expect(b, L.msgTwoFactorMissedMojang)
    } finally {
      T.notPremium(NAME)
    }
  })

  await test('2fa: admin turns it off while the player owes the code: a Mojang join finishes, a password login starts again', async () => {
    const NAME = process.env.TFAOFFM || 'TfaOffMoj'
    const ONLINE = crypto.randomUUID()
    const off = async (name) => T.assert(T.re(L.msgAdmin2faDisabled).test(await T.rcon(`directauth 2fa ${name} off`)), 'not disabled')
    await makePremium(NAME, '127.0.0.217', ONLINE)
    try {
      let b = await joinOk(NAME, '127.0.0.217')
      await T.expect(b, L.msgAutoLogin)
      await enable2fa(b)
      await logout(b)
      b = await joinOk(NAME, '127.0.0.217')
      await T.expect(b, L.msgTwoFactorCodeRequest)
      T.send(b, '/me jailed_off')
      await T.expect(b, L.msgUseCommands)
      b.mark = b.msgs.length
      await off(NAME)
      await T.expect(b, L.msgTwoFactorDisabledByAdmin)
      await T.expect(b, L.msgAutoLogin)
      T.send(b, '/me free_off')
      await T.expect(b, /free_off/)

      // Con el login a medias (esperando a Mojang): no se le pide el código del secreto anterior
      await enable2fa(b)
      await logout(b)
      await T.premium(NAME, ONLINE, { delayMs: 3000 })
      const asked = T.hasJoinedRequests(NAME)
      const pending = T.join(NAME, '127.0.0.217', { timeout: 30000 })
      for (let i = 0; i < 100 && T.hasJoinedRequests(NAME) === asked; i++) await T.sleep(50)
      T.assert(T.hasJoinedRequests(NAME) > asked, 'the join never asked Mojang')
      await off(NAME)
      b = await pending
      T.assert(b.spawned, `turned away: ${b.kickReason}`)
      await T.expect(b, L.msgAutoLogin)
      T.assert(!b.msgs.some((m) => T.re(L.msgTwoFactorCodeRequest).test(m)), 'asked for a code of the old secret')
    } finally {
      T.notPremium(NAME)
    }

    // Con contraseña: sigue en la jaula hasta otro /login, ya sin código
    const PASS = process.env.TFAOFFP || 'TfaOffPw'
    let p = await register(PASS, '127.0.0.218')
    await enable2fa(p)
    await logout(p)
    p = await joinOk(PASS, '127.0.0.218')
    T.send(p, `/login ${PW}`)
    await T.expect(p, L.msgTwoFactorCodeRequest)
    p.mark = p.msgs.length
    await off(PASS)
    await T.expect(p, L.msgTwoFactorDisabledByAdmin)
    await T.expectNo(p, L.msgAuthenticated, 500)
    await T.sleep(1100)
    T.send(p, `/login ${PW}`)
    await T.expect(p, L.msgAuthenticated)
  })

  await test('2fa: with twoFactor "ops" an Online Mode operator without it also stays in the jail until /2fa', async () => {
    const NAME = 'TfaPOp'
    await makePremium(NAME, '127.0.0.172', '00000000-0000-4000-8000-0000000003fa')
    await T.rcon(`op ${NAME}`)
    await T.setConfig({ twoFactor: 'ops' })
    try {
      // Mojang lo identifica, pero no basta: un token de sesión robado también pasa por Mojang
      const b = await joinOk(NAME, '127.0.0.172')
      await T.expect(b, L.msgTwoFactorScanRequiredOps)
      const secret = await T.expectSecret(b)
      await T.expectNo(b, L.msgAutoLogin, 300)
      T.send(b, '/time set 5000')
      await T.expect(b, L.msgUseCommands)
      T.send(b, `/2fa ${await nextCode(secret)}`)
      await T.expect(b, L.msgTwoFactorEnabled)
      await T.expect(b, L.msgAutoLogin)
      T.send(b, '/time set 6000')
      await T.expect(b, /Set the time to 6000/)
    } finally {
      await T.setConfig({ twoFactor: 'optional' })
      await T.rcon(`deop ${NAME}`)
      T.notPremium(NAME)
    }
  })

  await test('2fa: with twoFactor "everyone" nobody leaves the jail without it; mod payloads wait for the setup; a reload to "optional" lets them in', async () => {
    const NAME = 'TfaEvery'
    const ACTION = 'directauth_test:action' // paquete de la mod de pruebas (ver "Otras mods" más abajo)
    // Cuentas de antes de exigirla
    let old = await register('TfaOld', '127.0.0.174'); await logout(old)
    old = await register('TfaOld2', '127.0.0.175'); await logout(old)
    await T.setConfig({ twoFactor: 'everyone', loginTimeout: 5 })
    try {
      await T.rcon('datest clear')
      // Registro nuevo: se queda en la jaula con el QR hasta confirmar el código
      const b = await joinOk(NAME, '127.0.0.173')
      await T.expect(b, L.msgWelcome)
      await T.sleep(3500)
      T.send(b, `/register ${PW}`)
      await T.expect(b, L.msgTwoFactorScanRequired)
      const secret = await T.expectSecret(b)
      // Solo las dos líneas del QR (la de cuenta registrada sobra: la del QR ya dice que sigue)
      await T.sleep(300)
      T.assert(chatLines(b).length === 2, `register + required setup sent ${chatLines(b).length} chat lines: ${JSON.stringify(chatLines(b))}`)
      T.send(b, '/me jailed_setup')
      await T.expect(b, L.msgUseCommands)
      T.sendPayload(b, ACTION, 'held_setup')
      // El plazo de loginTimeout volvió a empezar al registrarse (ya pasaron más de 5 s desde la entrada)
      await T.sleep(3000)
      await T.expectConnected(b, 100)
      T.assert((await T.datestLog(NAME)).length === 0, 'a mod payload ran before the setup')
      T.send(b, '/2fa off 123456')
      await T.expect(b, L.errNotAuthenticated)
      // El código, escrito en el chat
      T.send(b, await nextCode(secret))
      await T.expect(b, L.msgTwoFactorEnabled)
      T.send(b, '/me free_setup')
      await T.expect(b, /free_setup/)
      await T.sleep(500)
      T.assert((await T.datestLog(NAME)).includes('action:held_setup'), 'held mod payload not delivered after the setup')
      // Con "everyone" no se puede quitar
      T.send(b, `/2fa off ${await nextCode(secret)}`)
      await T.expect(b, L.errTwoFactorRequiredOnServer)
      await T.quit(b)

      // Cuenta sin ella: tras la contraseña, a configurarla; repetir /login no hace nada
      old = await joinOk('TfaOld', '127.0.0.174')
      await T.expect(old, L.msgLoginRequest)
      T.send(old, `/login ${PW}`)
      await T.expect(old, L.msgTwoFactorScanRequired)
      const oldSecret = await T.expectSecret(old)
      await T.sleep(300)
      T.assert(chatLines(old).length === 2, `login + required setup sent ${chatLines(old).length} chat lines: ${JSON.stringify(chatLines(old))}`)
      T.send(old, `/login ${PW}`)
      await T.expect(old, L.msgTwoFactorRequired)
      T.send(old, `/2fa ${await nextCode(oldSecret)}`)
      await T.expect(old, L.msgTwoFactorEnabled)
      await T.expect(old, L.msgAuthenticated)
      await T.quit(old)

      // Esperando a configurarla cuando el admin vuelve a "optional": entra sin ella
      old = await joinOk('TfaOld2', '127.0.0.175')
      T.send(old, `/login ${PW}`)
      await T.expect(old, L.msgTwoFactorScanRequired)
      await T.setConfig({ twoFactor: 'optional' })
      await T.expect(old, L.msgAuthenticated)
      T.assert(T.user('TfaOld2').totpSecret == null, 'enabled without a code')
      T.send(old, '/me free_old2')
      await T.expect(old, /free_old2/)
    } finally {
      await T.setConfig({ twoFactor: 'optional', loginTimeout: 60 })
    }
  })

  await test('2fa: with twoFactor "disabled" nobody can set it up, but accounts that have it keep it and can turn it off', async () => {
    let has = await register('TfaDisOn', '127.0.0.176')
    const secret = await enable2fa(has)
    await logout(has)
    const none = await register('TfaDisOff', '127.0.0.177')
    await T.setConfig({ twoFactor: 'disabled' })
    try {
      T.send(none, '/2fa')
      await T.expect(none, L.errTwoFactorDisabledOnServer)
      T.assert(T.user('TfaDisOff').totpSecret == null, 'set up while disabled')
      // Sigue pidiéndose el código a quien ya la tenía
      has = await login2fa('TfaDisOn', '127.0.0.176', secret)
      await T.sleep(1100) // cooldown del código del login (loginCooldownMs)
      T.send(has, `/2fa off ${await nextCode(secret)}`)
      await T.expect(has, L.msgTwoFactorDisabled)
      T.assert(T.user('TfaDisOn').totpSecret == null, 'not turned off')
    } finally {
      await T.setConfig({ twoFactor: 'optional' })
    }
  })

  await test('2fa: an account kept for the downgrade test', async () => {
    // restart.js (con DOWNGRADE_REF) comprueba que una versión anterior deja entrar a esta cuenta
    // solo con la contraseña, y que al volver a esta versión se le pide otra vez el código
    const b = await register('TfaKeep', '127.0.0.162')
    await enable2fa(b)
  })

  // ========== Hashes antiguos ==========
  await test('legacy hashes log in and end up in the format 1.1/1.2 can read', async () => {
    const make = (iters) => {
      const salt = crypto.randomBytes(16)
      const hash = crypto.pbkdf2Sync('legacy1', salt, iters, 32, 'sha256')
      return salt.toString('base64') + ':' + hash.toString('base64')
    }
    // [nombre, hash guardado, ¿debe reescribirse?]
    const cases = [
      ['OldTen', make(10000), true], // DirectAuth 1.0.0
      ['OldHund', make(100000), false], // 1.1/1.2: ya es el formato actual
      ['OldDev', '100000:' + make(100000), true] // compilaciones previas a la publicación
    ]
    for (const [name, stored, rewritten] of cases) {
      T.db('INSERT INTO users(username, passwordHash, isPremium) VALUES(?, ?, 0)', [name.toLowerCase(), stored], { write: true })
      const b = await joinOk(name, '127.0.0.39')
      await T.expect(b, L.msgLoginRequest)
      T.send(b, '/login wrongpw')
      await T.expect(b, L.errWrongPassword)
      await T.sleep(1100)
      T.send(b, '/login legacy1')
      await T.expect(b, L.msgAuthenticated)
      await T.sleep(800)
      const h = T.user(name).passwordHash
      T.assert(T.verifiesLikeOldVersions(h, 'legacy1'), `${name}: hash not readable by 1.1/1.2: ${h}`)
      T.assert((h !== stored) === rewritten, `${name}: ${rewritten ? 'not rewritten' : 'rewritten for no reason'}`)
      await T.quit(b)
    }
  })

  await test('database: a fresh database gets the current schema and no backup', async () => {
    T.assert(T.schemaVersion() === 4, `user_version ${T.schemaVersion()}`)
    T.assert(T.dbBackups().length === 0, `unexpected backups: ${T.dbBackups()}`)
  })

  // ========== Premium ==========
  const ON = '069a79f4-44e9-4726-a5be-fca90e38aaf5' // Notch
  const OFF = T.offlineUUID('Notch')
  const nd = (u) => u.replace(/-/g, '')

  // Sin ficheros que mover: no se crea nada bajo la UUID de Mojang
  const noMojangFiles = (uuid) => ['playerdata', 'stats', 'advancements'].filter((d) => fs.readdirSync(path.join(T.WORLD, d)).some((f) => f.startsWith(uuid)))
  // Propiedades (skin) que el cliente recibe de un jugador
  const skinSent = (b, textures) => JSON.stringify(b.playerInfo).includes(textures)

  await test('premium: /online keeps the account UUID, moves nothing and keeps the player connected', async () => {
    // Los objetos que otras pruebas tiran en el spawn acabarían en su inventario
    await T.rcon('kill @e[type=item]')
    const b = await register('Notch', '127.0.0.40')
    await T.rcon('clear Notch')
    await T.rcon('give Notch minecraft:diamond 7')
    await T.sleep(300)
    T.send(b, '/online')
    await T.expect(b, L.msgOnlineModeKeepsData)
    await T.expect(b, L.msgPremiumWarning)
    T.send(b, '/online wrongpw')
    await T.expect(b, L.errWrongPasswordSimple)
    T.send(b, `/online ${PW}`)
    await T.expect(b, L.msgVerifying)
    await T.expect(b, L.msgPremiumEnabled, 15000)
    await T.expectConnected(b, 500)
    const u = T.user('Notch')
    T.assert(u.isPremium === 1 && u.onlineUUID === ON && u.playerUUID === OFF && u.offlineUUID === null, `db: ${JSON.stringify(u)}`)
    await T.quit(b)
    await T.waitGone('Notch')
    T.assert(noMojangFiles(ON).length === 0, `files under the Mojang UUID: ${noMojangFiles(ON)}`)
  })

  await test('premium: a Mojang-verified join plays with the account UUID, inventory and skin', async () => {
    const textures = await T.premium('Notch', ON)
    const b = await joinOk('Notch', '127.0.0.41')
    await T.expect(b, L.msgAutoLogin)
    T.assert(b._client.uuid === OFF, `joined as ${b._client.uuid}`)
    T.assert(await T.countItem('Notch', 'minecraft:diamond') === 7, `inventory: ${await T.countItem('Notch', 'minecraft:diamond')}`)
    T.assert(skinSent(b, textures), 'Mojang skin not kept')
    await T.quit(b)
    await T.waitGone('Notch')
    T.assert(noMojangFiles(ON).length === 0, `files under the Mojang UUID: ${noMojangFiles(ON)}`)
  })

  await test('premium: offline impostors (any case) and other Mojang accounts cannot join', async () => {
    T.notPremium('Notch')
    for (const name of ['Notch', 'notch']) {
      const b = await T.join(name, '127.0.0.41')
      await T.sleep(500)
      T.assert(!b.spawned, `${name} spawned into a premium account`)
    }
    // Mojang confirma el nombre, pero con la cuenta de otro (p. ej. el nombre cambió de dueño)
    await T.premium('Notch', '00000000-0000-4000-8000-000000000042')
    const logAt = T.serverLogSize()
    const other = await T.join('Notch', '127.0.0.41')
    await T.sleep(500)
    T.notPremium('Notch')
    T.assert(!other.connected, 'another Mojang account stayed connected')
    // Se rechaza en el login ("Notch (/ip:puerto)"), antes de que vanilla eche a quien juegue con esa UUID
    T.assert(!other.spawned, 'another Mojang account got into the world')
    const reason = T.strip(L.msgPremiumError).split('\n')[0]
    // Sin NeoForge, el log lleva los códigos de color del mensaje
    T.assert(T.strip(T.serverLogSince(logAt)).split('\n').some((l) => l.includes('Notch (') && l.includes(`lost connection: ${reason}`)), `no "${reason}" kick in the server log`)
  })

  await test('premium: admin disables online mode while offline; the account keeps its UUID', async () => {
    await adminCmd('/directauth online Notch false', T.re(L.msgAdminPremiumUpdated), 10000)
    const u = T.user('Notch')
    T.assert(u.isPremium === 0 && u.onlineUUID === null && u.playerUUID === OFF, `db: ${JSON.stringify(u)}`)
    const b = await login('Notch', '127.0.0.42')
    T.assert(b._client.uuid === OFF, `joined as ${b._client.uuid}`)
    T.assert(await T.countItem('Notch', 'minecraft:diamond') === 7, `inventory: ${await T.countItem('Notch', 'minecraft:diamond')}`)
  })

  await test('premium: admin enable needs the player online only if the account has no UUID yet', async () => {
    // Notch ya tiene su UUID guardada: se puede activar sin él, y sigue conectado si lo está
    await adminCmd('/directauth online Notch true', T.re(L.msgAdminPremiumUpdated), 15000)
    T.assert(T.user('Notch').isPremium === 1 && T.user('Notch').playerUUID === OFF, `db: ${JSON.stringify(T.user('Notch'))}`)
    const b = await register('jeb_', '127.0.0.44')
    await logout(b)
    await adminCmd('/directauth online jeb_ true', T.re(L.errAdminEnableNeedsPlayer), 10000)
    T.assert(T.user('jeb_').isPremium === 0, 'enabled while offline')
    const j = await login('jeb_', '127.0.0.44')
    await adminCmd('/directauth online jeb_ true', T.re(L.msgAdminPremiumUpdated), 15000)
    await T.expectConnected(j, 500)
    const u = T.user('jeb_')
    T.assert(u.isPremium === 1 && /^[0-9a-f-]{36}$/.test(u.onlineUUID) && u.playerUUID === T.offlineUUID('jeb_'), `db: ${JSON.stringify(u)}`)
    await adminCmd('/directauth online jeb_ false', T.re(L.msgAdminPremiumUpdated), 10000)
    await T.expectConnected(j, 300)
    T.assert(T.user('jeb_').isPremium === 0 && T.user('jeb_').playerUUID === T.offlineUUID('jeb_'), 'not disabled again')
  })

  await test('premium: accounts converted by older versions keep the Mojang UUID in both modes', async () => {
    // Como la dejaba 1.3.0: datos migrados a la UUID de Mojang, sin playerUUID
    T.db("UPDATE users SET isPremium = 1, onlineUUID = ?, offlineUUID = ?, playerUUID = NULL WHERE username = 'notch'", [ON, OFF], { write: true })
    await T.premium('Notch', ON)
    const b = await joinOk('Notch', '127.0.0.45')
    await T.expect(b, L.msgAutoLogin)
    T.assert(b._client.uuid === ON, `premium join as ${b._client.uuid}`)
    await T.rcon('give Notch minecraft:emerald 3')
    await T.sleep(300)
    await T.quit(b)
    T.notPremium('Notch')
    await adminCmd('/directauth online Notch false', T.re(L.msgAdminPremiumUpdated), 10000)
    T.assert(T.user('Notch').playerUUID === ON, `db: ${JSON.stringify(T.user('Notch'))}`)
    for (const name of ['Notch', 'notch']) {
      const o = await login(name, '127.0.0.45')
      T.assert(o._client.uuid === ON, `${name} offline join as ${o._client.uuid}`)
      T.assert(await T.countItem(name, 'minecraft:emerald') === 3, `${name} inventory: ${await T.countItem(name, 'minecraft:emerald')}`)
      await T.quit(o)
    }
  })

  await test('premium: names that are not valid Mojang names are never looked up', async () => {
    const b = await register('Notch#', '127.0.0.43')
    T.send(b, `/online ${PW}`)
    await T.expect(b, L.errMojangNotFound, 10000)
    T.assert(T.user('Notch#').isPremium === 0, 'Notch# became premium')
  })

  await test('premium: a join that does not get the account UUID is turned away', async () => {
    const b = await register('BadUuid', '127.0.0.46')
    await logout(b)
    // UUID ilegible (DB editada a mano): el login no puede darle la de la cuenta
    T.db("UPDATE users SET playerUUID = 'abc' WHERE username = 'baduuid'", [], { write: true })
    const logAt = T.serverLogSize()
    const j = await T.join('BadUuid', '127.0.0.46')
    await T.sleep(500)
    T.assert(!j.connected, 'joined with another UUID')
    T.assert(T.serverLogSince(logAt).includes('instead of the account'), 'no warning in the server log')
    T.db("UPDATE users SET playerUUID = NULL WHERE username = 'baduuid'", [], { write: true })
    await login('BadUuid', '127.0.0.46')
  })

  await test('premium: a connection of an Online Mode account keeps its preloaded account when another one of the account leaves mid-login', async () => {
    const NAME = process.env.PRELOAD || 'Preload'
    const ONLINE = '00000000-0000-4000-8000-00000000a0a0'
    // Juega con su UUID offline, distinta de la de Mojang: el login tiene que cambiarla
    await makePremium(NAME, '127.0.0.192', ONLINE)
    try {
      const first = await joinOk(NAME, '127.0.0.192')
      await T.expect(first, L.msgAutoLogin)
      // La segunda conexión espera a Mojang 3 s; la primera sale mientras tanto
      await T.premium(NAME, ONLINE, { delayMs: 3000 })
      const asked = T.hasJoinedRequests(NAME)
      const pending = T.join(NAME, '127.0.0.193', { timeout: 30000 })
      for (let i = 0; i < 100 && T.hasJoinedRequests(NAME) === asked; i++) await T.sleep(50)
      T.assert(T.hasJoinedRequests(NAME) > asked, 'the second connection never asked Mojang')
      await T.quit(first)
      await T.waitGone(NAME)
      const second = await pending
      T.assert(second.spawned && second.connected, `second connection turned away: ${second.kickReason}`)
      await T.expect(second, L.msgAutoLogin)
      T.assert(second._client.uuid === T.offlineUUID(NAME), `joined as ${second._client.uuid}`)
    } finally {
      T.notPremium(NAME)
    }
  })

  // ========== UUID de la cuenta (/directauth uuid, elección en /online) ==========
  const DB_ON = '61699b2e-d327-4a01-9f1e-0ea8c3f06bc6' // Dinnerbone
  const DB_OFF = T.offlineUUID('Dinnerbone')

  await test('uuid: admin shows the UUIDs and switches an account to its Mojang player and back, moving nothing', async () => {
    await T.rcon('kill @e[type=item]')
    const b = await register('Dinnerbone', '127.0.0.47')
    let out = await T.rcon('directauth uuid Dinnerbone')
    T.assert(out.includes(DB_OFF) && out.includes(DB_ON) && T.re(L.msgUuidPlaysWithLogin).test(out), `info: ${JSON.stringify(out)}`)

    // A la de Mojang, que aún no tiene jugador: aviso, y quien estaba conectado vuelve a entrar
    const a = await admin()
    T.send(a, '/directauth uuid Dinnerbone mojang')
    await T.expect(a, T.re(L.msgAdminUuidChanged), 15000)
    await T.expect(a, T.re(L.msgAdminUuidNoData))
    await T.expectKick(b, L.msgAdminUuidKick)
    T.assert(T.user('Dinnerbone').playerUUID === DB_ON, `db: ${JSON.stringify(T.user('Dinnerbone'))}`)
    const m = await login('Dinnerbone', '127.0.0.47')
    T.assert(m._client.uuid === DB_ON, `joined as ${m._client.uuid}`)
    await T.rcon('give Dinnerbone minecraft:gold_ingot 5')
    await T.sleep(300)
    await T.quit(m)
    await T.waitGone('Dinnerbone')

    // De vuelta a la offline, que sí tiene jugador (sin aviso); el de Mojang se queda guardado
    out = await T.rcon('directauth uuid Dinnerbone offline')
    T.assert(T.re(L.msgAdminUuidChanged).test(out) && !T.re(L.msgAdminUuidNoData).test(out), `offline: ${JSON.stringify(out)}`)
    await T.sleep(1100) // loginCooldownMs desde el /login anterior
    const o = await login('Dinnerbone', '127.0.0.47')
    T.assert(o._client.uuid === DB_OFF, `joined as ${o._client.uuid}`)
    T.assert(await T.countItem('Dinnerbone', 'minecraft:gold_ingot') === 0, 'gold followed the UUID change')
    T.assert(exists(`playerdata/${DB_ON}.dat`), 'Mojang player file gone')
    out = await T.rcon('directauth uuid Dinnerbone offline')
    T.assert(T.re(L.msgAdminUuidUnchanged).test(out), `unchanged: ${JSON.stringify(out)}`)
    out = await T.rcon('directauth uuid Dinnerbone')
    T.assert(out.includes(`Plays with: ${DB_OFF}`) && (out.match(/player saved on/g) || []).length === 2, `info: ${JSON.stringify(out)}`)

    // Errores: UUID mal escrita, UUID de otra cuenta, cuenta inexistente
    out = await T.rcon('directauth uuid Dinnerbone 1-2-3-4-5')
    T.assert(T.re(L.errAdminUuidInvalid).test(out), `invalid: ${JSON.stringify(out)}`)
    out = await T.rcon(`directauth uuid jeb_ ${DB_OFF.toUpperCase()}`)
    T.assert(T.re(L.errAdminUuidInUse).test(out) && T.user('jeb_').playerUUID !== DB_OFF, `in use: ${JSON.stringify(out)}`)
    out = await T.rcon('directauth uuid NoSuchUser3 offline')
    T.assert(T.re(L.errAdminUserNotFound).test(out), `not found: ${JSON.stringify(out)}`)
    T.assert(T.user('Dinnerbone').playerUUID === DB_OFF, `db: ${JSON.stringify(T.user('Dinnerbone'))}`)
  })

  await test('uuid: /online lets the player choose the player their Minecraft account has in the world', async () => {
    const o = await login('Dinnerbone', '127.0.0.47')
    T.send(o, `/online ${PW}`)
    await T.expect(o, T.re(L.msgOnlineChoice), 15000)
    T.assert(T.user('Dinnerbone').isPremium === 0, 'enabled before choosing')
    T.send(o, '/directauth confirm')
    await T.expect(o, T.re(L.errChooseOption))
    T.send(o, '/directauth confirm current')
    await T.expect(o, L.msgPremiumEnabled, 10000)
    await T.expectConnected(o, 300)
    let u = T.user('Dinnerbone')
    T.assert(u.isPremium === 1 && u.onlineUUID === DB_ON && u.playerUUID === DB_OFF, `current: ${JSON.stringify(u)}`)

    // Quien no es el dueño de la cuenta de Minecraft elige su jugador: queda pendiente de que
    // Mojang lo confirme, no lo consigue, y si un admin le quita el Modo Online se borra
    await adminCmd('/directauth online Dinnerbone false', T.re(L.msgAdminPremiumUpdated), 10000)
    const chooseMojang = async (bot) => {
      T.send(bot, `/online ${PW}`)
      await T.expect(bot, T.re(L.msgOnlineChoice), 15000)
      T.send(bot, '/directauth confirm mojang')
      await T.expectKick(bot, L.msgOnlineMojangPlayerKick, 10000)
      await T.waitGone('Dinnerbone')
    }
    await chooseMojang(o)
    u = T.user('Dinnerbone')
    T.assert(u.isPremium === 1 && u.onlineUUID === DB_ON && u.playerUUID === DB_OFF && u.pendingPlayerUUID === DB_ON, `pending: ${JSON.stringify(u)}`)
    const info = await T.rcon('directauth uuid Dinnerbone')
    T.assert(T.re(L.msgUuidPending).test(info), `info: ${JSON.stringify(info)}`)
    const impostor = await T.join('Dinnerbone', '127.0.0.47')
    await T.sleep(500)
    T.assert(!impostor.spawned, 'joined a premium account without Mojang')
    await adminCmd('/directauth online Dinnerbone false', T.re(L.msgAdminPremiumUpdated), 10000)
    u = T.user('Dinnerbone')
    T.assert(u.isPremium === 0 && u.playerUUID === DB_OFF && u.pendingPlayerUUID === null, `after disable: ${JSON.stringify(u)}`)
    await T.sleep(1100) // loginCooldownMs
    const again = await login('Dinnerbone', '127.0.0.47')
    T.assert(again._client.uuid === DB_OFF, `impostor joined as ${again._client.uuid}`)
    T.assert(await T.countItem('Dinnerbone', 'minecraft:gold_ingot') === 0, 'impostor got the Mojang player')

    // El dueño: elige, vuelve a entrar con Mojang y ya juega con ese jugador
    await chooseMojang(again)
    await T.premium('Dinnerbone', DB_ON)
    const p = await joinOk('Dinnerbone', '127.0.0.48')
    await T.expect(p, L.msgAutoLogin)
    T.notPremium('Dinnerbone')
    T.assert(p._client.uuid === DB_ON, `joined as ${p._client.uuid}`)
    T.assert(await T.countItem('Dinnerbone', 'minecraft:gold_ingot') === 5, `inventory: ${await T.countItem('Dinnerbone', 'minecraft:gold_ingot')}`)
    await T.sleep(300)
    u = T.user('Dinnerbone')
    T.assert(u.playerUUID === DB_ON && u.pendingPlayerUUID === null, `applied: ${JSON.stringify(u)}`)
    // Ya es suya: sigue con ella aunque le quiten el Modo Online
    await adminCmd('/directauth online Dinnerbone false', T.re(L.msgAdminPremiumUpdated), 10000)
    T.assert(T.user('Dinnerbone').playerUUID === DB_ON, `kept: ${JSON.stringify(T.user('Dinnerbone'))}`)
  })

  await test('2fa: /online confirmed after the account got Online Mode another way changes nothing', async () => {
    const NAME = 'Searge' // cuenta de Minecraft real: /online la busca en Mojang
    const b = await register(NAME, '127.0.0.235')
    const secret = await enable2fa(b)
    await T.sleep(1100)
    T.send(b, `/online ${PW}`)
    await T.expect(b, L.msgConfirmCodeRequest, 15000)
    // Mientras espera el código, otra conexión de la cuenta lo activa y elige el jugador de Mojang
    const PENDING = crypto.randomUUID()
    T.db('UPDATE users SET isPremium = 1, onlineUUID = ?, playerUUID = ?, pendingPlayerUUID = ? WHERE username = ?', [PENDING, T.offlineUUID(NAME), PENDING, NAME.toLowerCase()], { write: true })
    const before = T.user(NAME)
    T.send(b, `/directauth confirm ${await nextCode(secret)}`)
    await T.expect(b, L.msgAlreadyPremium)
    const after = T.user(NAME)
    for (const column of ['isPremium', 'onlineUUID', 'playerUUID', 'pendingPlayerUUID']) {
      T.assert(after[column] === before[column], `${column} overwritten: ${after[column]}, was ${before[column]}`)
    }
  })

  await test('2fa: /online also needs a code, before enabling Online Mode and before the choice of player', async () => {
    const NAME = 'Grumm' // cuenta de Minecraft real: /online la busca en Mojang
    const b = await register(NAME, '127.0.0.219')
    const secret = await enable2fa(b)
    const online = async () => {
      await T.sleep(1100)
      T.send(b, `/online ${PW}`)
      await T.expect(b, L.msgConfirmCodeRequest, 15000)
      T.assert(T.user(NAME).isPremium === 0, 'enabled without the code')
    }
    await online()
    T.send(b, `/directauth confirm ${wrongCode(secret)}`)
    await T.expect(b, L.errTwoFactorWrongCodeSimple)
    T.assert(T.user(NAME).isPremium === 0, 'enabled with a wrong code')
    await online()
    T.send(b, `/directauth confirm ${await nextCode(secret)}`)
    await T.expect(b, L.msgPremiumEnabled)
    let u = T.user(NAME)
    T.assert(u.isPremium === 1 && u.playerUUID === T.offlineUUID(NAME), `db: ${JSON.stringify(u)}`)
    // Con un jugador guardado bajo la UUID de Mojang: el código, y después la elección
    const mojang = u.onlineUUID
    await T.rcon(`directauth online ${NAME} false`)
    await T.rcon('save-all')
    await T.sleep(500)
    fs.copyFileSync(path.join(T.WORLD, 'playerdata', `${T.offlineUUID(NAME)}.dat`), path.join(T.WORLD, 'playerdata', `${mojang}.dat`))
    await online()
    T.assert(!b.msgs.some((m) => T.re(L.msgOnlineChoice).test(m)), 'choice offered before the code')
    T.send(b, `/directauth confirm ${await nextCode(secret)}`)
    await T.expect(b, L.msgOnlineChoice)
    T.assert(T.user(NAME).isPremium === 0, 'enabled before choosing')
    T.send(b, '/directauth confirm current')
    await T.expect(b, L.msgPremiumEnabled)
    u = T.user(NAME)
    T.assert(u.isPremium === 1 && u.playerUUID === T.offlineUUID(NAME) && u.pendingPlayerUUID === null, `db: ${JSON.stringify(u)}`)
  })

  await test('uuid: a character given to an account can only be opened by that account', async () => {
    const ID = process.env.CHARID || 'Q'
    const FOO = `ChFoo${ID}`; const BAR = `ChBar${ID}`; const low = FOO.toLowerCase()
    const FOO_UUID = T.offlineUUID(FOO)
    const TAKEN = T.re(L.errCharacterTaken)
    let bar = await register(BAR, '127.0.0.228')
    await logout(bar)
    const out = await T.rcon(`directauth uuid ${BAR} ${FOO_UUID}`)
    T.assert(T.re(L.msgAdminUuidChanged).test(out), `uuid not set: ${out}`)
    await T.sleep(1100)
    bar = await login(BAR, '127.0.0.228')
    T.assert(bar._client.uuid === FOO_UUID, `joined as ${bar._client.uuid}`)

    // Sin cuenta, y con Bar jugando
    const refused = async (what) => {
      const b = await T.join(FOO, '127.0.0.229')
      T.assert(!b.spawned, `${what}: got into the world`)
      await T.expectKick(b, TAKEN)
      T.assert(!b.kickReason.toLowerCase().includes(BAR.toLowerCase()), `the other account is named: ${b.kickReason}`)
      await T.expectConnected(bar, 500)
    }
    await refused('without an account')
    T.send(bar, '/me still_bar')
    await T.expect(bar, /still_bar/)

    // Otra variante de mayúsculas es otro jugador: puede registrarse y jugar con el suyo...
    const foo = await register(low, '127.0.0.229')
    T.assert(foo._client.uuid === T.offlineUUID(low), `joined as ${foo._client.uuid}`)
    T.send(foo, '/me own_character')
    await T.expect(foo, /own_character/)
    await T.quit(foo)
    await T.waitGone(low)
    // ...pero esa cuenta no abre el jugador de Bar
    await refused('with an account made as another case variant')
    const again = await joinOk(low, '127.0.0.229')
    await T.expect(again, L.msgSessionRestored)
    await logout(again)

    // Control: cuando Bar deja ese jugador, Foo vuelve a entrar con él
    const back = await T.rcon(`directauth uuid ${BAR} offline`)
    T.assert(T.re(L.msgAdminUuidChanged).test(back), `uuid not set: ${back}`)
    await T.expectKick(bar, L.msgAdminUuidKick)
    await T.waitGone(BAR)
    await T.sleep(1100)
    const owner = await login(FOO, '127.0.0.229')
    T.assert(owner._client.uuid === FOO_UUID, `joined as ${owner._client.uuid}`)
    await T.sleep(1100)
    bar = await login(BAR, '127.0.0.228')
    T.assert(bar._client.uuid === T.offlineUUID(BAR), `joined as ${bar._client.uuid}`)
  })

  await test('uuid: a character given to another account while its player is in the jail cannot be registered', async () => {
    const ID = process.env.CHARID || 'Q'
    const NAME = `ChRace${ID}`; const BAR = `ChRaceBar${ID}`
    const bar = await register(BAR, '127.0.0.230')
    await logout(bar)
    const b = await joinOk(NAME, '127.0.0.231')
    await T.expect(b, L.msgWelcome)
    await T.sleep(1100)
    // El comando se niega mientras ese jugador está conectado: se escribe en la base de datos, como
    // si el cambio hubiera llegado entre su comprobación y la entrada
    T.db('UPDATE users SET playerUUID = ? WHERE username = ?', [T.offlineUUID(NAME), BAR.toLowerCase()], { write: true })
    T.send(b, `/register ${PW}`)
    await T.expectKick(b, L.errCharacterTaken)
    T.assert(!T.user(NAME), 'the account was registered')
    // Control: sin el cambio se registra
    T.db('UPDATE users SET playerUUID = NULL WHERE username = ?', [BAR.toLowerCase()], { write: true })
    await T.waitGone(NAME)
    await register(NAME, '127.0.0.231')
  })

  // ---- Lista blanca, operadores y baneos (van por UUID) ----
  const accessList = (file, uuid) => JSON.parse(fs.readFileSync(path.join(T.RUN, file), 'utf8')).find((e) => e.uuid === uuid)
  const WL = 'whitelist.json'; const OPS = 'ops.json'; const BANS = 'banned-players.json'

  await test('uuid: /directauth uuid moves the whitelist, operator and ban entries of the account', async () => {
    const NAME = process.env.UUIDLIST || 'UuidLists'
    const OLD = T.offlineUUID(NAME)
    const NEW = crypto.randomUUID()
    const NEW2 = crypto.randomUUID()
    let b = await register(NAME, '127.0.0.220')
    await T.rcon(`whitelist add ${NAME}`)
    await T.rcon(`op ${NAME}`)
    T.assert(accessList(WL, OLD) && accessList(OPS, OLD), 'setup: not listed')
    const level = accessList(OPS, OLD).level
    await logout(b)
    await T.rcon('whitelist on')
    try {
      // Sin conectar y sin UUID guardada: se encuentra por el nombre
      let out = await T.rcon(`directauth uuid ${NAME} ${NEW}`)
      T.assert(T.re(L.msgAdminUuidChanged).test(out) && out.includes(`${L.txtUuidWhitelist}, ${L.txtUuidOperator}`) && !out.includes(L.txtUuidBan), `answer: ${JSON.stringify(out)}`)
      T.assert(!accessList(WL, OLD) && !accessList(OPS, OLD), 'still listed under the old UUID')
      T.assert(accessList(WL, NEW) && accessList(OPS, NEW)?.level === level, `not listed under the new UUID: ${JSON.stringify(accessList(OPS, NEW))}`)
      await T.sleep(1100)
      b = await login(NAME, '127.0.0.220')
      T.assert(b._client.uuid === NEW, `joined as ${b._client.uuid}`)
      T.send(b, '/time set 1500')
      await T.expect(b, /Set the time to 1500/)
      // Control: la lista blanca está activa
      const no = await T.join('NotListed', '127.0.0.221')
      T.assert(!no.spawned, 'control: the whitelist lets anyone in')

      // Baneado: con otra UUID sigue baneado
      await T.rcon(`ban ${NAME} testing`)
      await T.waitGone(NAME)
      out = await T.rcon(`directauth uuid ${NAME} ${NEW2}`)
      T.assert(out.includes(L.txtUuidBan), `answer: ${JSON.stringify(out)}`)
      T.assert(!accessList(BANS, NEW) && accessList(BANS, NEW2)?.reason === 'testing', 'the ban did not move')
      const banned = await T.join(NAME, '127.0.0.220')
      T.assert(!banned.spawned, 'got rid of the ban by changing UUID')
      // Sin nada en las listas, no se dice nada de ellas
      const PLAIN = NAME + '2'
      await T.rcon('whitelist off')
      b = await register(PLAIN, '127.0.0.222')
      out = await T.rcon(`directauth uuid ${PLAIN} ${crypto.randomUUID()}`)
      T.assert(T.re(L.msgAdminUuidChanged).test(out) && !T.re(L.msgAdminUuidLists).test(out), `answer: ${JSON.stringify(out)}`)
    } finally {
      await T.rcon('whitelist off')
      await T.rcon(`pardon ${NAME}`)
      await T.rcon(`deop ${NAME}`)
    }
  })

  await test('uuid: giving an account the character of another person and undoing it leaves each one with their own list entries', async () => {
    const FOO = process.env.UNDOFOO || 'UndoFoo'; const BAR = process.env.UNDOBAR || 'UndoBar'
    const F = T.offlineUUID(FOO); const B = T.offlineUUID(BAR)
    const uuid = async (target) => {
      const out = await T.rcon(`directauth uuid ${BAR} ${target}`)
      T.assert(T.re(L.msgAdminUuidChanged).test(out), `uuid not set: ${out}`)
      return out
    }
    const same = (file, id, before, what) => T.assert(JSON.stringify(accessList(file, id)) === JSON.stringify(before), `${what}: ${JSON.stringify(accessList(file, id))}, before ${JSON.stringify(before)}`)
    await logout(await register(FOO, '127.0.0.232'))
    await logout(await register(BAR, '127.0.0.233'))
    await T.rcon(`whitelist add ${FOO}`)
    await T.rcon(`op ${FOO}`)
    await T.rcon(`ban ${BAR} bar_ban`)
    const op = accessList(OPS, F); const white = accessList(WL, F)
    T.assert(op?.name === FOO && white?.name === FOO && accessList(BANS, B), 'setup: not listed')
    try {
      let out = await uuid(F)
      T.assert(out.includes(L.txtUuidBan) && !out.includes(L.txtUuidOperator) && !out.includes(L.txtUuidWhitelist), `answer: ${out}`)
      same(OPS, F, op, 'operator entry of Foo'); same(WL, F, white, 'whitelist entry of Foo')
      T.assert(accessList(BANS, F)?.name === BAR, 'the banned account got rid of its ban')
      let b = await T.join(BAR, '127.0.0.233')
      T.assert(!b.spawned, 'the banned account joined with the other character')

      await uuid('offline')
      same(OPS, F, op, 'operator entry of Foo after the undo'); same(WL, F, white, 'whitelist entry of Foo after the undo')
      T.assert(!accessList(OPS, B) && !accessList(WL, B), 'Bar ended up in the lists of Foo')
      T.assert(!accessList(BANS, F), 'the ban of Bar stayed on Foo')
      T.assert(accessList(BANS, B)?.reason === 'bar_ban', 'the ban of Bar was lost')
      b = await T.join(BAR, '127.0.0.233')
      T.assert(!b.spawned, 'the banned account joined after the undo')
      // Control: Foo entra y sigue siendo operador
      await T.sleep(1100)
      const foo = await login(FOO, '127.0.0.232')
      T.send(foo, '/time set 1700')
      await T.expect(foo, /Set the time to 1700/)
      await logout(foo)

      // Si cada uno tiene sus entradas, tampoco se tocan: Bar no pierde la suya ni refuerza la de Foo
      await T.rcon(`pardon ${BAR}`)
      T.assert(!accessList(BANS, B), 'setup: Bar still banned')
      await T.rcon(`datest op ${BAR} ${B} 4 true`)
      await T.rcon(`datest op ${FOO} ${F} 2 false`)
      await T.rcon(`datest ban ${FOO} ${F} 24 foo_ban`)
      await T.rcon(`datest ban ${BAR} ${B} 0 bar_ban`)
      const before = [accessList(OPS, F), accessList(OPS, B), accessList(BANS, F), accessList(BANS, B)]
      const intact = (when) => [[OPS, F], [OPS, B], [BANS, F], [BANS, B]].forEach(([file, id], i) => same(file, id, before[i], `${when}, ${file} ${id === F ? FOO : BAR}`))
      out = await uuid(F)
      T.assert(!T.re(L.msgAdminUuidLists).test(out), `answer: ${out}`)
      intact('after giving it')
      await uuid('offline')
      intact('after the undo')
    } finally {
      for (const [name, id] of [[FOO, F], [BAR, B]]) {
        await T.rcon(`deop ${name}`)
        await T.rcon(`pardon ${name}`)
        T.assert(!accessList(OPS, id) && !accessList(BANS, id), `cleanup: ${name} still listed`)
      }
    }
  })

  await test('uuid: when the account has entries under both UUIDs, the stronger one stays', async () => {
    const NAME = process.env.MERGE || 'MergeLists'
    const OLD = T.offlineUUID(NAME)
    await logout(await register(NAME, '127.0.0.234'))
    const run = async (from, to, bans) => {
      const next = crypto.randomUUID()
      await T.rcon(`datest op ${NAME} ${OLD} ${from[0]} ${from[1]}`)
      await T.rcon(`datest op ${NAME} ${next} ${to[0]} ${to[1]}`)
      await T.rcon(`datest ban ${NAME} ${OLD} ${bans[0]} from_old`)
      await T.rcon(`datest ban ${NAME} ${next} ${bans[1]} from_new`)
      const out = await T.rcon(`directauth uuid ${NAME} ${next}`)
      T.assert(T.re(L.msgAdminUuidChanged).test(out), `uuid not set: ${out}`)
      const result = { op: accessList(OPS, next), ban: accessList(BANS, next), oldOp: accessList(OPS, OLD) }
      await T.rcon(`directauth uuid ${NAME} offline`)
      await T.rcon(`deop ${NAME}`)
      await T.rcon(`pardon ${NAME}`)
      T.assert(!accessList(OPS, OLD) && !accessList(BANS, OLD), 'cleanup: still listed')
      return result
    }
    let r = await run([4, false], [1, true], [0, 24])
    T.assert(r.op.level === 4 && r.op.bypassesPlayerLimit === true && !r.oldOp, `operator: ${JSON.stringify(r)}`)
    T.assert(r.ban.expires === 'forever' && r.ban.reason === 'from_old', `ban: ${JSON.stringify(r.ban)}`)
    r = await run([1, true], [4, false], [24, 0])
    T.assert(r.op.level === 4 && r.op.bypassesPlayerLimit === true && !r.oldOp, `operator: ${JSON.stringify(r)}`)
    T.assert(r.ban.expires === 'forever' && r.ban.reason === 'from_new', `ban: ${JSON.stringify(r.ban)}`)
    r = await run([2, false], [2, false], [48, 24])
    T.assert(r.op.level === 2 && r.op.bypassesPlayerLimit === false, `operator: ${JSON.stringify(r.op)}`)
    T.assert(r.ban.reason === 'from_old', `ban: ${JSON.stringify(r.ban)}`)
  })

  await test('uuid: with the Mojang player chosen in /online, whitelist and operator follow only once Mojang verifies the join', async () => {
    const NAME = process.env.PENDLIST || 'PendLists'
    const OLD = T.offlineUUID(NAME)
    const ONLINE = crypto.randomUUID()
    let b = await register(NAME, '127.0.0.223')
    await T.rcon(`whitelist add ${NAME}`)
    await T.rcon(`op ${NAME}`)
    await logout(b)
    // Como la deja /online al elegir el jugador de Mojang
    T.db('UPDATE users SET isPremium = 1, onlineUUID = ?, playerUUID = ?, pendingPlayerUUID = ? WHERE username = ?', [ONLINE, OLD, ONLINE, NAME.toLowerCase()], { write: true })
    const unchanged = (who) => T.assert(accessList(WL, OLD) && accessList(OPS, OLD) && !accessList(WL, ONLINE) && !accessList(OPS, ONLINE), `${who} changed the lists`)
    await T.rcon('whitelist on')
    try {
      T.notPremium(NAME)
      b = await T.join(NAME, '127.0.0.224')
      T.assert(!b.spawned, 'joined without Mojang')
      unchanged('a join without Mojang')
      const STRANGER = crypto.randomUUID()
      await T.premium(NAME, STRANGER)
      b = await T.join(NAME, '127.0.0.224')
      await T.sleep(500)
      T.assert(!b.connected, 'another Mojang account stayed connected')
      unchanged('another Mojang account')
      T.assert(!accessList(WL, STRANGER) && !accessList(OPS, STRANGER), 'another Mojang account got listed')

      await T.premium(NAME, ONLINE)
      const logAt = T.serverLogSize()
      b = await joinOk(NAME, '127.0.0.223')
      await T.expect(b, L.msgAutoLogin)
      T.assert(b._client.uuid === ONLINE, `joined as ${b._client.uuid}`)
      T.send(b, '/time set 1600')
      await T.expect(b, /Set the time to 1600/)
      await T.sleep(300)
      T.assert(accessList(WL, ONLINE) && accessList(OPS, ONLINE), 'lists did not follow the account')
      T.assert(!accessList(WL, OLD) && !accessList(OPS, OLD), 'still listed under the old UUID')
      T.assert(/chosen in \/online\); copied from .*whitelist=true, operator=true/.test(T.serverLogSince(logAt)), 'not in the server log')
    } finally {
      T.notPremium(NAME)
      await T.rcon('whitelist off')
      await T.rcon(`deop ${NAME}`)
    }
  })

  // ========== Config ==========
  await test('config: malformed JSON on reload keeps old settings and file', async () => {
    const cfgPath = path.join(T.CFG_DIR, 'DirectAuth-config.json')
    const good = fs.readFileSync(cfgPath, 'utf8')
    fs.writeFileSync(cfgPath, '{ "language": "es", ')
    try {
      const out = await T.rcon('directauth reload')
      T.assert(T.re(L.errConfigReloadFailed).test(out), `reload output: ${out}`)
      T.assert(fs.readFileSync(cfgPath, 'utf8') === '{ "language": "es", ', 'malformed file was overwritten')
      const b = await joinOk('CfgBot', '127.0.0.44')
      await T.expect(b, L.msgWelcome) // sigue en inglés
    } finally {
      fs.writeFileSync(cfgPath, good)
      await T.rcon('directauth reload')
    }
  })

  await test('config: the migrationMap of older versions is dropped', async () => {
    const cfgPath = path.join(T.CFG_DIR, 'DirectAuth-config.json')
    fs.writeFileSync(cfgPath, JSON.stringify({ ...T.readConfig(), migrationMap: { playerdata: 'RENAME' } }, null, 2))
    const out = await T.rcon('directauth reload')
    T.assert(T.re(L.msgConfigReloaded).test(out), `reload output: ${out}`)
    T.assert(!('migrationMap' in T.readConfig()), 'migrationMap still in the file')
  })

  // ========== Extra ==========
  await test('jail: item pickup and mounting are blocked', async () => {
    let b = await register(process.env.PICK || 'Pick', '127.0.0.70')
    await logout(b)
    const PICK = process.env.PICK || 'Pick'
    b = await joinOk(PICK, '127.0.0.70')
    await T.expect(b, L.msgLoginRequest)
    await T.sleep(500)
    const p = await T.posOf(PICK)
    await T.rcon(`summon minecraft:item ${p[0]} ${p[1] + 0.5} ${p[2]} {Item:{id:"minecraft:emerald",count:3},PickupDelay:0}`)
    await T.sleep(1500)
    T.assert(await T.countItem(PICK, 'minecraft:emerald') === 0, 'picked up an item while jailed')
    await T.rcon('kill @e[type=item]')
    await T.rcon(`summon minecraft:boat ${p[0] + 1} ${p[1]} ${p[2]}`)
    await T.sleep(500)
    const boat = Object.values(b.entities).find((e) => e.name === 'boat')
    T.assert(boat, 'boat not visible')
    b.mount(boat)
    await T.sleep(800)
    T.assert(!(await rconTest(`execute as ${PICK} if predicate {condition:"minecraft:entity_properties",entity:"this",predicate:{vehicle:{}}}`)), 'mounted the boat while jailed')
    // Control positivo: tras el login sí se puede
    T.send(b, `/login ${PW}`)
    await T.expect(b, L.msgAuthenticated)
    await T.sleep(500)
    await T.rcon('kill @e[type=boat]')
    const pl = await T.posOf(PICK)
    await T.rcon(`summon minecraft:boat ${pl[0] + 1} ${pl[1]} ${pl[2]}`)
    await T.sleep(500)
    const boat2 = Object.values(b.entities).find((e) => e.name === 'boat')
    b.mount(boat2)
    await T.sleep(800)
    T.assert(await rconTest(`execute as ${PICK} if predicate {condition:"minecraft:entity_properties",entity:"this",predicate:{vehicle:{}}}`), 'control: could not mount after login')
    b.dismount()
    await T.sleep(300)
    await T.rcon('kill @e[type=boat]')
    const p2 = await T.posOf(PICK)
    await T.rcon(`summon minecraft:item ${p2[0]} ${p2[1] + 0.5} ${p2[2]} {Item:{id:"minecraft:emerald",count:3},PickupDelay:0}`)
    await T.sleep(1500)
    T.assert(await T.countItem(PICK, 'minecraft:emerald') === 3, 'control: could not pick up after login')
  })

  await test('jail: damage (health and absorption), healing, XP pickup and attacks are blocked', async () => {
    const NAME = process.env.HURT || 'Hurt'
    const IP = '127.0.0.75'
    let b = await register(NAME, IP)
    // Con vida a medias al salir: en pacífico se regenera sola (heal), salvo en la jaula.
    // Antes, esperar a que acabe la invulnerabilidad de los 3 s tras entrar
    await T.sleep(2500)
    await T.rcon(`damage ${NAME} 10`)
    await T.sleep(200)
    T.assert(Number((await T.rcon(`data get entity ${NAME} Health`)).match(/(-?[\d.]+)f?\s*$/)?.[1]) <= 11, 'control: damage did not apply before logging out')
    await logout(b)
    const health = async () => Number((await T.rcon(`data get entity ${NAME} Health`)).match(/(-?[\d.]+)f?\s*$/)?.[1])
    const absorption = async () => Number((await T.rcon(`data get entity ${NAME} AbsorptionAmount`)).match(/(-?[\d.]+)f?\s*$/)?.[1])
    const xp = async () => Number((await T.rcon(`xp query ${NAME} points`)).match(/(\d+) experience points/)?.[1])
    const pigHealth = async () => Number((await T.rcon('data get entity @e[type=pig,tag=hurtTest,limit=1] Health')).match(/(-?[\d.]+)f?\s*$/)?.[1])

    b = await joinOk(NAME, IP)
    await T.expect(b, L.msgLoginRequest)
    await T.sleep(500)
    const h0 = await health()
    T.assert(h0 > 0 && h0 <= 11, `unexpected health at join: ${h0}`)
    // Curación: regeneración natural y un efecto de regeneración
    await T.rcon(`effect give ${NAME} minecraft:regeneration 30 4`)
    await T.sleep(2500)
    T.assert(await health() === h0, `healed while jailed: ${h0} -> ${await health()}`)
    // Daño con corazones de absorción: ni la vida ni la absorción bajan
    await T.rcon(`effect give ${NAME} minecraft:absorption 60 1`)
    await T.sleep(300)
    const a0 = await absorption()
    T.assert(a0 === 8, `absorption not applied: ${a0}`)
    await T.rcon(`damage ${NAME} 6 minecraft:generic`)
    await T.sleep(300)
    T.assert(await health() === h0 && await absorption() === a0, `took damage while jailed: health ${await health()}, absorption ${await absorption()}`)
    // Experiencia
    const p = await T.posOf(NAME)
    await T.rcon(`summon minecraft:experience_orb ${p[0]} ${p[1] + 0.3} ${p[2]} {Value:3}`)
    await T.sleep(1500)
    T.assert(await xp() === 0, `picked up XP while jailed: ${await xp()}`)
    // Atacar a un cerdo a su lado
    await T.rcon('kill @e[type=pig]')
    await T.rcon(`summon minecraft:pig ${p[0] + 1.5} ${p[1]} ${p[2]} {NoAI:1b,Tags:["hurtTest"]}`)
    await T.sleep(500)
    const pig = Object.values(b.entities).find((e) => e.name === 'pig')
    T.assert(pig, 'pig not visible')
    b.attack(pig)
    await T.sleep(500)
    T.assert(await pigHealth() === 10, `attacked while jailed: pig health ${await pigHealth()}`)

    // Controles positivos tras el login
    T.send(b, `/login ${PW}`)
    await T.expect(b, L.msgAuthenticated)
    await T.sleep(1500)
    T.assert(await health() > h0, `control: no healing after /login (${h0} -> ${await health()})`)
    await T.rcon(`effect clear ${NAME} minecraft:regeneration`)
    const a1 = await absorption()
    await T.rcon(`damage ${NAME} 6 minecraft:generic`)
    await T.sleep(300)
    T.assert(await absorption() < a1, `control: absorption not spent after /login (${a1} -> ${await absorption()})`)
    await T.sleep(600) // tiempo de invulnerabilidad del golpe anterior
    const h1 = await health()
    await T.rcon(`damage ${NAME} 4 minecraft:generic`)
    await T.sleep(300)
    T.assert(await health() < h1, `control: no damage after /login (${h1} -> ${await health()})`)
    await T.rcon('kill @e[type=experience_orb]')
    const p2 = await T.posOf(NAME)
    await T.rcon(`summon minecraft:experience_orb ${p2[0]} ${p2[1] + 0.3} ${p2[2]} {Value:3}`)
    await T.sleep(1500)
    T.assert(await xp() > 0, 'control: no XP pickup after /login')
    // /login lo devuelve a donde salió: el cerdo, a su lado
    await T.rcon(`tp @e[type=pig,tag=hurtTest] ${p2[0] + 1.5} ${p2[1]} ${p2[2]}`)
    await T.sleep(500)
    const pig2 = Object.values(b.entities).find((e) => e.name === 'pig')
    await b.lookAt(pig2.position.offset(0, 0.5, 0), true)
    b.attack(pig2)
    await T.sleep(500)
    T.assert(await pigHealth() < 10, 'control: attack after /login did not hurt the pig')
    await T.rcon('kill @e[type=pig]')
  })

  // El vehículo en el que salió no vuelve al mundo hasta que se autentica (JailedVehicles)
  const boatRiding = (name) => rconTest(`execute as ${name} on vehicle if entity @s[type=minecraft:boat,tag=rideTest]`)
  const boatInWorld = () => rconTest('execute if entity @e[type=boat,tag=rideTest]')
  const boatPos = async () => {
    const r = await T.rcon('data get entity @e[type=boat,tag=rideTest,limit=1] Pos')
    const m = r.match(/\[(-?[\d.E-]+)d, (-?[\d.E-]+)d, (-?[\d.E-]+)d\]/)
    return m ? m.slice(1).map(Number) : null
  }
  // Monta a b en una barca en x, z y sale; devuelve dónde estaba la barca
  async function rideAndQuit (b, name, x, z) {
    await T.rcon('kill @e[type=boat]')
    await T.rcon(`tp ${name} ${x} -60 ${z}`)
    await T.sleep(500)
    await T.rcon(`summon minecraft:boat ${x} -60 ${z + 2} {Tags:["rideTest"]}`)
    await T.sleep(500)
    const boat = Object.values(b.entities).find((e) => e.name === 'boat')
    T.assert(boat, 'boat not visible')
    b.mount(boat)
    await T.sleep(800)
    T.assert(await boatRiding(name), 'control: could not mount the boat before logging out')
    const pos = await boatPos()
    T.assert(pos, 'boat not found before logging out')
    await T.quit(b)
    await T.waitGone(name)
    // Vanilla quita el vehículo del mundo con el jugador y lo vuelve a poner al entrar
    T.assert(!(await boatInWorld()), 'boat still in the world while its rider is offline')
    return pos
  }
  async function expectRidingAt (name, before) {
    await T.sleep(800)
    T.assert(await boatRiding(name), `${name} is not riding the boat`)
    const after = await boatPos()
    T.assert(after && T.near(after, before, 1), `boat moved from ${before} to ${after}`)
    T.assert(T.near(await T.posOf(name), before, 1.5), `${name} not at the boat: ${await T.posOf(name)}`)
    const count = await T.rcon('execute if entity @e[type=boat,tag=rideTest]')
    T.assert(/count: 1\b/.test(count), `expected exactly one boat: ${count}`)
  }

  await test('vehicle on rejoin: not in the world while jailed, the owner rides it again after /login', async () => {
    const NAME = process.env.RIDER || 'Rider'
    let b = await register(NAME, '127.0.0.76')
    const before = await rideAndQuit(b, NAME, 40.5, 40.5)
    // Desde otra IP (sin sesión de gracia): entra en la jaula, y el vehículo no aparece
    b = await joinOk(NAME, '127.0.0.77')
    await T.expect(b, L.msgLoginRequest)
    await T.sleep(1500)
    T.assert(!(await boatInWorld()), 'the boat is in the world while the jailed player is online')
    T.assert(T.near(await T.posOf(NAME), SPAWN, 1.6), `jailed rider not at spawn: ${await T.posOf(NAME)}`)
    // Al salir se guarda el fichero, que conserva el vehículo
    await T.quit(b)
    await T.waitGone(NAME)
    T.assert(!(await boatInWorld()), 'the jailed player left the boat in the world')
    // Control positivo: el dueño entra con contraseña desde otra IP y vuelve a estar en la barca
    b = await login(NAME, '127.0.0.78')
    await expectRidingAt(NAME, before)
    await T.quit(b)
    await T.rcon('kill @e[type=boat]')
  })

  await test('vehicle on rejoin: a restored grace session rides it again at once', async () => {
    const NAME = process.env.RIDER2 || 'Rider2'
    let b = await register(NAME, '127.0.0.79')
    const before = await rideAndQuit(b, NAME, 46.5, 40.5)
    b = await joinOk(NAME, '127.0.0.79')
    await T.expect(b, L.msgSessionRestored)
    await expectRidingAt(NAME, before)
    await T.quit(b)
    await T.rcon('kill @e[type=boat]')
  })

  await test('changepassword keeps Online Mode columns', async () => {
    const b = await register('KeepOn', '127.0.0.71')
    T.db("UPDATE users SET isPremium = 1, onlineUUID = '00000000-0000-0000-0000-000000000001', offlineUUID = 'x' WHERE username = 'keepon'", [], { write: true })
    T.send(b, `/changepassword ${PW} newpass9`)
    await T.expect(b, L.msgConfirmRequest)
    T.send(b, '/directauth confirm')
    await T.expect(b, L.msgPasswordChanged)
    const u = T.user('KeepOn')
    T.assert(u.isPremium === 1 && u.onlineUUID === '00000000-0000-0000-0000-000000000001' && u.offlineUUID === 'x', `columns changed: ${JSON.stringify(u)}`)
  })

  await test('duplicate login by an impostor does not move the owner', async () => {
    const owner = await register('Own', '127.0.0.72')
    await T.rcon('tp Own 33 -60 33')
    await T.sleep(500)
    const imp = await joinOk('Own', '127.0.0.73')
    await T.expectKick(owner, /.*/) // vanilla: "You logged in from another location"
    await T.expect(imp, L.msgLoginRequest)
    await T.sleep(500)
    T.assert(T.near(await T.posOf('Own'), SPAWN), `impostor not at spawn: ${await T.posOf('Own')}`)
    await T.quit(imp)
    const back = await joinOk('Own', '127.0.0.72')
    await T.expect(back, L.msgSessionRestored)
    await T.sleep(500)
    T.assert(T.near(await T.posOf('Own'), [33.5, -60, 33.5]), `owner not restored: ${await T.posOf('Own')}`)
  })

  await test('duplicate login from the same IP does not inherit the session of the player it kicks', async () => {
    const NAME = process.env.DUPIP || 'OwnSameIp'
    let owner = await register(NAME, '127.0.0.225')
    // Control: sin duplicado, la sesión se guarda al salir
    await T.quit(owner)
    await T.waitGone(NAME)
    owner = await joinOk(NAME, '127.0.0.225')
    await T.expect(owner, L.msgSessionRestored)
    const second = await joinOk(NAME, '127.0.0.225')
    await T.expectKick(owner, /.*/)
    await T.expect(second, L.msgLoginRequest)
    await T.expectNo(second, L.msgSessionRestored, 500)
    T.send(second, '/me jailed_dup')
    await T.expect(second, L.msgUseCommands)
    T.send(second, `/login ${PW}`)
    await T.expect(second, L.msgAuthenticated)
    // Y no queda anotado para después: al salir él, su sesión sí se guarda
    await T.quit(second)
    await T.waitGone(NAME)
    const back = await joinOk(NAME, '127.0.0.225')
    await T.expect(back, L.msgSessionRestored)
  })

  await test('positions file: never-played players are not stored, jailed players are', async () => {
    const POSCHK = 'PosChk' + crypto.randomBytes(2).toString('hex')
    const jailed = await register(POSCHK, '127.0.0.' + (80 + Math.floor(Math.random() * 100)))
    await logout(jailed)
    const j2 = await joinOk(POSCHK, jailed.ip)
    await T.expect(j2, L.msgLoginRequest)
    const NEVER = 'Never' + crypto.randomBytes(3).toString('hex')
    const fresh = await joinOk(NEVER, '127.0.0.74')
    await T.expect(fresh, L.msgWelcome)
    await T.sleep(800)
    const pos = JSON.parse(fs.readFileSync(path.join(T.CFG_DIR, 'DirectAuth_positions.json'), 'utf8'))
    T.assert(!pos[T.offlineUUID(NEVER)], 'never-played player stored')
    T.assert(pos[T.offlineUUID(POSCHK)], 'jailed player not stored')
  })

  // ========== Posición escondida al entrar (HiddenPositions) ==========
  const firstPos = (b) => b.positions[0] && [b.positions[0].x, b.positions[0].y, b.positions[0].z]
  const hiddenLine = (name) => new RegExp(`${name} joined hidden at spawn; real position`)

  await test('hidden join: a returning jailed player gets the spawn first (dimension, position, entities); the file keeps the real position; /login restores it', async () => {
    const NAME = process.env.HIDE || 'Hide'
    const REAL = [296.5, 70, 296.5]
    let b = await register(NAME, '127.0.0.194')
    // Una posición de muerte (vanilla la envía en el paquete de login: brújula de recuperación)
    await T.rcon(`tp ${NAME} 30 -60 -30`)
    await T.sleep(500)
    await T.rcon(`kill ${NAME}`)
    await T.sleep(1500)
    // Su posición real: una plataforma en el Nether, con un armor stand al lado
    await T.rcon('execute in minecraft:the_nether run forceload add 288 288 304 304')
    for (let i = 0; i < 100 && !/Successfully/.test(await T.rcon('execute in minecraft:the_nether run fill 292 69 292 300 74 300 minecraft:air')); i++) await T.sleep(100)
    await T.rcon('execute in minecraft:the_nether run fill 292 69 292 300 69 300 minecraft:obsidian')
    await T.rcon('kill @e[type=armor_stand,tag=hideTest]')
    await T.rcon('execute in minecraft:the_nether run summon minecraft:armor_stand 298.5 70 296.5 {Tags:["hideTest"],NoGravity:1b,CustomName:\'"HideStand"\'}')
    await T.rcon(`execute in minecraft:the_nether run tp ${NAME} ${REAL.join(' ')}`)
    await T.sleep(1500)
    T.assert((await T.dimOf(NAME)) === 'minecraft:the_nether', `setup: in ${await T.dimOf(NAME)}`)
    await logout(b)

    // Desde otra IP: ni el paquete de login, ni la primera posición, ni las entidades de su sitio
    b = await joinOk(NAME, '127.0.0.195')
    await T.expect(b, L.msgLoginRequest)
    await T.sleep(1000)
    T.assert(b.loginPacket && b.loginPacket.worldState.name === 'minecraft:overworld', `login packet dimension: ${b.loginPacket && b.loginPacket.worldState.name}`)
    T.assert(T.near(firstPos(b), SPAWN, 2), `first position sent: ${firstPos(b)}`)
    T.assert(!b.positions.some((p) => T.near([p.x, p.y, p.z], REAL, 20)), `real position sent: ${JSON.stringify(b.positions.map((p) => [p.x, p.y, p.z]))}`)
    const standId = b.registry.entitiesByName.armor_stand.id
    const near = b.entitySpawns.filter((e) => e.type === standId || T.near([e.x, e.y, e.z], REAL, 20))
    T.assert(near.length === 0, `entities of its real position sent: ${JSON.stringify(near.map((e) => [e.type, e.x, e.y, e.z]))}`)
    // La brújula de recuperación sigue igual: la posición de muerte llega en el paquete de login
    const death = b.loginPacket.worldState.death
    T.assert(death && death.dimensionName === 'minecraft:overworld' && death.location.x === 30 && death.location.z === -30,
      `death location: ${JSON.stringify(death)}`)
    T.assert(hiddenLine(NAME).test(T.serverLogSince(b.logOffset)), 'no "joined hidden" line in the server log')
    // En disco sigue la posición real (autoguardado, cierre inesperado, desinstalar DirectAuth...)
    await T.rcon('save-all')
    const saved = await T.playerFile(T.offlineUUID(NAME))
    T.assert(saved.Dimension === 'minecraft:the_nether' && T.near(saved.Pos, REAL), `saved: ${saved.Dimension} ${saved.Pos}`)
    // Pero la entidad está en el spawn (lo que ve /data)
    T.assert(T.near(await T.posOf(NAME), SPAWN, 2), `jailed at ${await T.posOf(NAME)}`)

    // Control positivo: /login lo devuelve a su sitio, y vuelve a ver el armor stand
    T.send(b, `/login ${PW}`)
    await T.expect(b, L.msgAuthenticated)
    await T.sleep(1500)
    T.assert((await T.dimOf(NAME)) === 'minecraft:the_nether' && T.near(await T.posOf(NAME), REAL), `after /login at ${await T.dimOf(NAME)} ${await T.posOf(NAME)}`)
    T.assert(b.entitySpawns.some((e) => e.type === standId), 'control: armor stand not sent after /login')
    // Ya autenticado, sus guardados escriben donde está
    await T.rcon(`execute in minecraft:the_nether run tp ${NAME} 297.5 70 297.5`)
    await T.sleep(500)
    await T.rcon('save-all')
    const after = await T.playerFile(T.offlineUUID(NAME))
    T.assert(T.near(after.Pos, [297.5, 70, 297.5], 0.5), `saved after /login: ${after.Pos}`)
    await T.rcon('kill @e[type=armor_stand,tag=hideTest]')
    await T.rcon('execute in minecraft:the_nether run forceload remove 288 288 304 304')
  })

  await test('hidden join: for other mods, a player hidden from another dimension never left it (per-dimension inventories)', async () => {
    const NAME = process.env.DIMEV || 'DimEv'
    // Los cambios de dimensión que han visto las demás mods desde la última vez
    // (AFTER_PLAYER_CHANGE_WORLD; Fabric API no tiene un evento de antes del viaje, como NeoForge)
    let seen = 0
    const events = async () => {
      const all = await T.datestLog(NAME)
      const fresh = all.slice(seen)
      seen = all.length
      return fresh.join(' ')
    }
    const expectEvents = async (what, expected) => {
      const got = await events()
      T.assert(got === expected, `${what}: expected [${expected}], got [${got}]`)
    }
    const goTo = async (dim) => {
      await T.rcon(`execute in ${dim} run tp ${NAME} 330.5 101 330.5`)
      await T.sleep(1000)
    }
    const login = async (b) => {
      T.send(b, `/login ${PW}`)
      await T.expect(b, L.msgAuthenticated)
      await T.sleep(1000)
    }
    for (const dim of ['minecraft:overworld', 'minecraft:the_end']) {
      await T.rcon(`execute in ${dim} run forceload add 330 330`)
      for (let i = 0; i < 100 && !/Successfully/.test(await T.rcon(`execute in ${dim} run fill 327 100 327 333 100 333 minecraft:obsidian`)); i++) await T.sleep(100)
    }
    let b = await register(NAME, '127.0.0.228')
    await goTo('minecraft:the_end')
    await expectEvents('control: a normal trip', 'changed:overworld>the_end')

    // Alguien entra con su nombre y se va; luego el dueño, por la jaula
    await logout(b)
    b = await joinOk(NAME, '127.0.0.229')
    await T.expect(b, L.msgLoginRequest)
    await T.sleep(500)
    await T.quit(b)
    await T.waitGone(NAME)
    b = await joinOk(NAME, '127.0.0.228')
    await T.expect(b, L.msgLoginRequest)
    await T.sleep(500)
    await expectEvents('in the jail', '')
    await login(b)
    T.assert((await T.dimOf(NAME)) === 'minecraft:the_end' && T.near(await T.posOf(NAME), [330.5, 101, 330.5]), `after /login at ${await T.dimOf(NAME)} ${await T.posOf(NAME)}`)
    await expectEvents('back with /login', 'changed:the_end>the_end')
    await goTo('minecraft:overworld')
    await expectEvents('control: the next trip is a normal one', 'changed:the_end>overworld')

    // Escondido desde el Overworld: ningún evento
    await logout(b)
    b = await joinOk(NAME, '127.0.0.228')
    await T.expect(b, L.msgLoginRequest)
    await login(b)
    await expectEvents('hidden from the overworld', '')

    // Algo lo saca de la jaula a otra dimensión (y la jaula lo devuelve): el primer viaje sale de la
    // suya; desde ahí, las mods ya saben dónde está, y en disco también
    await goTo('minecraft:the_end')
    await logout(b)
    b = await joinOk(NAME, '127.0.0.228')
    await T.expect(b, L.msgLoginRequest)
    await T.sleep(500)
    await events()
    await T.rcon(`execute in minecraft:the_nether run tp ${NAME} 330.5 101 330.5`)
    await T.sleep(1500)
    T.assert((await T.dimOf(NAME)) === 'minecraft:overworld', `the jail did not bring them back: ${await T.dimOf(NAME)}`)
    await expectEvents('dragged out of the jail', 'changed:the_end>the_nether changed:the_nether>overworld')
    await T.rcon('save-all')
    const saved = await T.playerFile(T.offlineUUID(NAME))
    T.assert(saved.Dimension === 'minecraft:overworld', `saved in ${saved.Dimension}`)
    await login(b)
    T.assert((await T.dimOf(NAME)) === 'minecraft:the_end' && T.near(await T.posOf(NAME), [330.5, 101, 330.5]), `after being dragged and /login at ${await T.dimOf(NAME)} ${await T.posOf(NAME)}`)
    await expectEvents('back with /login after being dragged', 'changed:overworld>the_end')
    for (const dim of ['minecraft:overworld', 'minecraft:the_end']) await T.rcon(`execute in ${dim} run forceload remove 330 330`)
  })

  await test('hidden join: a player file without statistics (no play time) is hidden too', async () => {
    const NAME = process.env.HIDE_NS || 'HideNoStats'
    let b = await register(NAME, '127.0.0.226')
    await T.rcon(`tp ${NAME} 640 -60 600`)
    await T.sleep(800)
    await logout(b)
    await T.waitGone(NAME)
    // Como un jugador traído de otro mundo, o con las estadísticas borradas
    fs.writeFileSync(path.join(T.WORLD, 'stats', `${T.offlineUUID(NAME)}.json`), '{"stats":{},"DataVersion":3955}')
    b = await joinOk(NAME, '127.0.0.227')
    await T.expect(b, L.msgLoginRequest)
    await T.sleep(500)
    T.assert(T.near(firstPos(b), SPAWN, 2), `first position sent: ${firstPos(b)}`)
    T.assert(!b.positions.some((p) => T.near([p.x, p.y, p.z], [640.5, -60, 600.5], 20)), 'real position sent')
    // Control positivo: /login lo devuelve a su sitio
    T.send(b, `/login ${PW}`)
    await T.expect(b, L.msgAuthenticated)
    await T.sleep(800)
    T.assert(T.near(await T.posOf(NAME), [640.5, -60, 600.5]), `after /login at ${await T.posOf(NAME)}`)
  })

  await test('hidden join: grace sessions and Online Mode auto-logins are not hidden (the first position is the real one)', async () => {
    const GR = process.env.HIDE_GR || 'HideGrace'
    let g = await register(GR, '127.0.0.196')
    await T.rcon(`tp ${GR} 600 -60 600`)
    await T.sleep(800)
    await T.quit(g)
    await T.waitGone(GR)
    g = await joinOk(GR, '127.0.0.196')
    await T.expect(g, L.msgSessionRestored)
    T.assert(T.near(firstPos(g), [600.5, -60, 600.5]), `grace: first position ${firstPos(g)}`)
    T.assert(!hiddenLine(GR).test(T.serverLogSince(g.logOffset)), 'grace: logged as hidden')

    const PR = process.env.HIDE_PR || 'HidePrem'
    const ONLINE = '00000000-0000-4000-8000-00000000b1de'
    let p = await register(PR, '127.0.0.197')
    await T.rcon(`tp ${PR} 620 -60 600`)
    await T.sleep(800)
    await logout(p)
    T.db('UPDATE users SET isPremium = 1, onlineUUID = ?, playerUUID = ? WHERE username = ?', [ONLINE, T.offlineUUID(PR), PR.toLowerCase()], { write: true })
    await T.premium(PR, ONLINE)
    try {
      p = await joinOk(PR, '127.0.0.198')
      await T.expect(p, L.msgAutoLogin)
      T.assert(T.near(firstPos(p), [620.5, -60, 600.5]), `premium: first position ${firstPos(p)}`)
      T.assert(!hiddenLine(PR).test(T.serverLogSince(p.logOffset)), 'premium: logged as hidden')
    } finally {
      T.notPremium(PR)
    }
  })

  await test('admin commands over RCON return their result', async () => {
    const timed = async (cmd) => { const t0 = Date.now(); const out = await T.rcon(cmd); return { out, ms: Date.now() - t0 } }
    let r = await timed('directauth resetpass NoSuchUser2 abcd')
    T.assert(T.re(L.errAdminUserNotFound).test(r.out), `not found: ${JSON.stringify(r.out)}`)
    const b = await register('RconUser', '127.0.0.100')
    r = await timed('directauth resetpass RconUser newpass5')
    T.assert(T.re(L.msgAdminResetSuccess).test(r.out), `resetpass: ${JSON.stringify(r.out)}`)
    await T.expectKick(b, L.msgAdminPasswordResetKick)
    console.log(`      resetpass over RCON answered in ${r.ms}ms`)
    r = await timed('directauth online RconUser true')
    T.assert(T.re(L.errAdminEnableNeedsPlayer).test(r.out), `online offline player: ${JSON.stringify(r.out)}`)
    r = await timed('directauth unregister RconUser')
    T.assert(T.re(L.msgAdminUnregisterSuccess).test(r.out), `unregister: ${JSON.stringify(r.out)}`)
    T.assert(!T.user('RconUser'), 'row still present')
    // Con consulta a Mojang
    r = await timed('directauth online Notch true')
    T.assert(/Online Mode status updated for Notch: true/.test(r.out), `online true: ${JSON.stringify(r.out)}`)
    console.log(`      online true (Mojang lookup) over RCON answered in ${r.ms}ms`)
    r = await timed('directauth online Notch false')
    T.assert(/Online Mode status updated for Notch: false/.test(r.out), `online false: ${JSON.stringify(r.out)}`)
    // Los comandos que no son de DirectAuth no esperan
    r = await timed('list')
    T.assert(/players online/.test(r.out) && r.ms < 500, `list: ${JSON.stringify(r)}`)
    r = await timed('directauth reload')
    T.assert(T.re(L.msgConfigReloaded).test(r.out), `reload: ${JSON.stringify(r.out)}`)
  })

  await test('disconnect during /register: account is created, nothing leaks to the next connection', async () => {
    const NAME = 'Quick' + crypto.randomBytes(2).toString('hex')
    const b = await joinOk(NAME, '127.0.0.94')
    await T.sleep(1100)
    b.chat(`/register ${PW}`)
    // Cortar sin esperar respuesta. El paquete pasa por la compresión (zlib, asíncrona) antes de
    // llegar al socket: sin la pausa, el corte podía adelantarse y el comando no salía nunca
    await T.sleep(50)
    b._client.socket.end()
    await T.sleep(1000)
    T.assert(T.user(NAME), 'account not created')
    // Según quién gane la carrera, la primera conexión llegó o no a autenticarse (y desde su IP
    // habría sesión de gracia); desde otra IP siempre hay que hacer login
    const b2 = await joinOk(NAME, '127.0.0.101')
    await T.expect(b2, L.msgLoginRequest)
    T.send(b2, 'chat_should_be_blocked')
    await T.expect(b2, L.msgUseCommands)
  })

  await test('disconnect during /login: the result never authenticates a newer connection', async () => {
    const NAME = 'Race' + crypto.randomBytes(2).toString('hex')
    let b = await register(NAME, '127.0.0.95')
    await logout(b)
    for (let i = 0; i < 3; i++) {
      b = await joinOk(NAME, '127.0.0.95')
      await T.expect(b, L.msgLoginRequest)
      await T.sleep(1100)
      b.chat(`/login ${PW}`)
      await T.sleep(50) // que el comando salga antes del corte (ver arriba)
      b._client.socket.end()
      // Reentrar desde otra IP (sin sesión de gracia) mientras el hash está en curso
      const imp = await joinOk(NAME, '127.0.0.96')
      await T.sleep(800)
      T.send(imp, 'should_be_blocked')
      await T.expect(imp, L.msgUseCommands)
      await T.quit(imp)
    }
  })

  // ========== Otras mods (mod de pruebas directauth_test, ver src/testmod) ==========
  const ACTION = 'directauth_test:action'
  const HELLO = 'directauth_test:hello'
  const SCREEN = 'directauth_test:screen'
  const DATA = 'directauth_test:data'
  const ARCH_CLAIM = 'directauth_test:arch_claim'
  const ARCH_TEAM = 'directauth_test:arch_team'
  const junk = (i) => `directauth_test:junk${i}`
  const sameSet = (a, b) => a.length === b.length && [...a].sort().join() === [...b].sort().join()
  // Nombres nuevos para repetir estas pruebas sobre el mismo mundo: FRESH=2 node tests.js ...
  // (el prefijo se mantiene porque el mod de pruebas decide por él qué simular)
  const fresh = (name) => name + (process.env.FRESH || '')

  await test('mod payloads from a jailed player wait for /login: only the last of each type runs, never after a disconnect', async () => {
    const NAME = fresh('ModPay')
    let b = await register(NAME, '127.0.0.110')
    await logout(b)
    await T.rcon('datest clear')
    b = await joinOk(NAME, '127.0.0.110')
    await T.expect(b, L.msgLoginRequest)
    // Un paquete único al conectar (como la clave de Simple Voice Chat) y una ráfaga de otro tipo
    // (como el movimiento que Epic Fight envía en cada tick)
    T.sendPayload(b, HELLO, 'once')
    for (let i = 1; i <= 300; i++) T.sendPayload(b, ACTION, 'a' + i)
    // Como Architectury en Fabric (FTB Quests, FTB Teams...): un tipo por mensaje, el último de cada uno
    T.sendArchPayload(b, ARCH_CLAIM, 'c1')
    T.sendArchPayload(b, ARCH_TEAM, 't1')
    T.sendArchPayload(b, ARCH_CLAIM, 'c2')
    await T.sleep(1500)
    let log = await T.datestLog(NAME)
    T.assert(log.length === 0, `the server ran mod payloads of a jailed player: ${log.slice(0, 5)}… (${log.length})`)
    T.send(b, `/login ${PW}`)
    await T.expect(b, L.msgAuthenticated)
    await T.sleep(800)
    log = await T.datestLog(NAME)
    T.assert(sameSet(log, ['hello:once', 'action:a300', 'arch:arch_team:t1', 'arch:arch_claim:c2']), `after /login expected the last of each type, got ${log.slice(0, 5)}… (${log.length})`)
    // Control positivo: autenticado, llegan al momento
    T.sendPayload(b, ACTION, 'live')
    await T.sleep(500)
    T.assert((await T.datestLog(NAME)).includes('action:live'), 'control: payload after /login did not run')
    await logout(b)

    // Lo enviado por una conexión que se va sin autenticarse no se ejecuta nunca
    await T.rcon('datest clear')
    b = await joinOk(NAME, '127.0.0.110')
    await T.expect(b, L.msgLoginRequest)
    T.sendPayload(b, ACTION, 'ghost')
    await T.sleep(300)
    await T.quit(b)
    b = await login(NAME, '127.0.0.110')
    await T.sleep(800)
    log = await T.datestLog(NAME)
    T.assert(!log.includes('action:ghost'), `payload of a connection that left unauthenticated ran later: ${log}`)
    await logout(b)

    // heldPayloadExceptions: esos paquetes pasan aunque el jugador esté en la jaula
    const cfgPath = path.join(T.CFG_DIR, 'DirectAuth-config.json')
    const original = fs.readFileSync(cfgPath, 'utf8')
    await T.setConfig({ heldPayloadExceptions: [HELLO] })
    try {
      await T.rcon('datest clear')
      b = await joinOk(NAME, '127.0.0.110')
      await T.expect(b, L.msgLoginRequest)
      T.sendPayload(b, HELLO, 'excepted')
      T.sendPayload(b, ACTION, 'held')
      await T.sleep(800)
      log = await T.datestLog(NAME)
      T.assert(sameSet(log, ['hello:excepted']), `with ${HELLO} excepted, expected only it while jailed, got ${log}`)
    } finally {
      fs.writeFileSync(cfgPath, original)
      await T.rcon('directauth reload')
    }
  })

  await test('vanilla op packets from a jailed op impostor are ignored (command blocks, difficulty, structures, NBT queries, books, recipes)', async () => {
    const NAME = fresh('OpImp')
    const IP = '127.0.0.111'
    let b = await register(NAME, IP)
    await T.rcon(`op ${NAME}`)
    await T.rcon(`gamemode creative ${NAME}`)
    await T.rcon(`recipe give ${NAME} minecraft:oak_planks`)
    await T.rcon(`clear ${NAME}`)
    await T.rcon(`item replace entity ${NAME} hotbar.0 with minecraft:writable_book`)
    await T.rcon(`item replace entity ${NAME} hotbar.1 with minecraft:oak_log`)
    await T.sleep(300)
    await logout(b)
    await T.rcon('setblock 3 -60 3 minecraft:command_block')
    await T.rcon('setblock 3 -60 5 minecraft:structure_block')
    await T.rcon('setblock 3 -60 7 minecraft:jigsaw')
    await T.rcon('kill @e[type=command_block_minecart]')
    await T.rcon('summon minecraft:command_block_minecart 5.5 -60 3.5')

    const nbtAnswers = []
    // Lo que intentaría un cliente modificado con permisos de op, y lo que hay que comprobar después
    const attempt = async (bot, word) => {
      const cart = Object.values(bot.entities).find((e) => e.name === 'command_block_minecart')
      T.assert(cart, 'command block minecart not visible')
      bot._client.write('update_command_block', { location: { x: 3, y: -60, z: 3 }, command: `say ${word}`, mode: 2, flags: 0 })
      bot._client.write('update_command_block_minecart', { entityId: cart.id, command: `say ${word}`, track_output: false })
      bot._client.write('update_structure_block', {
        location: { x: 3, y: -60, z: 5 }, action: 0, mode: 0, name: `datest:${word}`, offset_x: 0, offset_y: 1, offset_z: 0,
        size_x: 1, size_y: 1, size_z: 1, mirror: 0, rotation: 0, metadata: '', integrity: 1, seed: 0, flags: 0
      })
      bot._client.write('update_jigsaw_block', {
        location: { x: 3, y: -60, z: 7 }, name: `minecraft:${word}`, target: 'minecraft:empty', pool: 'minecraft:empty',
        finalState: 'minecraft:air', jointType: 'rollable', selection_priority: 0, placement_priority: 0
      })
      bot._client.write('set_difficulty', { newDifficulty: 'hard' })
      bot._client.write('lock_difficulty', { locked: true })
      bot._client.write('query_entity_nbt', { transactionId: 7, entityId: cart.id })
      bot._client.write('query_block_nbt', { transactionId: 8, location: { x: 3, y: -60, z: 3 } })
      bot._client.write('edit_book', { hand: 0, pages: [word], title: undefined })
      bot._client.write('craft_recipe_request', { windowId: 0, recipe: 'minecraft:oak_planks', makeAll: false })
      await T.sleep(1500)
    }
    const state = async () => ({
      commandBlock: await T.rcon('data get block 3 -60 3 Command'),
      minecart: await T.rcon('data get entity @e[type=command_block_minecart,limit=1] Command'),
      structure: await T.rcon('data get block 3 -60 5 name'),
      jigsaw: await T.rcon('data get block 3 -60 7 name'),
      difficulty: await T.rcon('difficulty'),
      book: await T.rcon(`data get entity ${NAME} Inventory[{Slot:0b}]`),
      // /clear también cuenta la rejilla de crafteo: el NBT del inventario no la incluye
      logInInventory: await rconTest(`execute if data entity ${NAME} Inventory[{id:"minecraft:oak_log"}]`)
    })

    try {
      b = await joinOk(NAME, IP)
      b._client.on('nbt_query_response', (p) => nbtAnswers.push(p))
      await T.expect(b, L.msgLoginRequest)
      await T.sleep(800)
      await attempt(b, 'jailed')
      let s = await state()
      const leaks = []
      if (s.commandBlock.includes('jailed')) leaks.push('command block rewritten')
      if (s.minecart.includes('jailed')) leaks.push('command block minecart rewritten')
      if (s.structure.includes('jailed')) leaks.push('structure block rewritten')
      if (s.jigsaw.includes('jailed')) leaks.push('jigsaw block rewritten')
      if (!/peaceful/i.test(s.difficulty)) leaks.push(`difficulty changed (${s.difficulty.trim()})`)
      if (nbtAnswers.length) leaks.push(`answered ${nbtAnswers.length} NBT queries`)
      if (s.book.includes('jailed')) leaks.push('book edited')
      if (!s.logInInventory) leaks.push('recipe placed in the crafting grid')

      // Controles positivos: tras /login los mismos paquetes sí funcionan (se comprueban aunque
      // haya fugas, para que el informe diga también si la prueba de cada paquete es válida)
      T.send(b, `/login ${PW}`)
      await T.expect(b, L.msgAuthenticated)
      await T.sleep(500)
      // ¿Quedó bloqueada la dificultad desde la jaula? Un op autenticado no podría cambiarla
      b._client.write('set_difficulty', { newDifficulty: 'easy' })
      await T.sleep(500)
      if (!/easy/i.test(await T.rcon('difficulty'))) {
        leaks.push('difficulty locked')
        b._client.write('lock_difficulty', { locked: false })
        await T.sleep(300)
      }
      // Devolver el tronco de la rejilla al inventario (cerrar el inventario la vacía), para que el
      // control de la receta no pase solo porque el intento desde la jaula ya lo movió
      b._client.write('close_window', { windowId: 0 })
      await T.sleep(300)
      const missing = []
      if (!(await rconTest(`execute if data entity ${NAME} Inventory[{id:"minecraft:oak_log"}]`))) missing.push('recipe (log not back in the inventory)')
      const answersBefore = nbtAnswers.length
      await attempt(b, 'control')
      s = await state()
      if (!s.commandBlock.includes('control')) missing.push('command block')
      if (!s.minecart.includes('control')) missing.push('minecart')
      if (!s.structure.includes('control')) missing.push('structure block')
      if (!s.jigsaw.includes('control')) missing.push('jigsaw')
      if (!/hard/i.test(s.difficulty)) missing.push('difficulty')
      if (nbtAnswers.length < answersBefore + 2) missing.push('NBT queries')
      if (!s.book.includes('control')) missing.push('book')
      if (s.logInInventory) missing.push('recipe')
      b._client.write('set_difficulty', { newDifficulty: 'normal' })
      await T.sleep(500)
      if (!/hard/i.test(await T.rcon('difficulty'))) missing.push('difficulty lock')
      T.assert(!leaks.length && !missing.length,
        (leaks.length ? 'jailed op impostor: ' + leaks.join(', ') + '. ' : '') +
        (missing.length ? 'control: did not work after /login: ' + missing.join(', ') : ''))
    } finally {
      // Deshacer aunque falle a medias: bloqueo de dificultad (solo un op autenticado puede
      // quitarlo), dificultad, op, modo de juego y bloques
      if (b.connected) {
        if (!b.msgs.some((m) => T.re(L.msgAuthenticated).test(m))) {
          T.send(b, `/login ${PW}`)
          await T.expect(b, L.msgAuthenticated).catch(() => {})
        }
        b._client.write('lock_difficulty', { locked: false })
        await T.sleep(300)
      }
      await T.rcon('difficulty peaceful')
      await T.rcon(`deop ${NAME}`)
      await T.rcon(`gamemode survival ${NAME}`).catch(() => {})
      await T.rcon('kill @e[type=command_block_minecart]')
      for (const z of [3, 5, 7]) await T.rcon(`setblock 3 -60 ${z} minecraft:air`)
    }
  })

  await test('screens from other mods: listed payloads wait for /login (only the last one), other payloads arrive at once', async () => {
    const cfgPath = path.join(T.CFG_DIR, 'DirectAuth-config.json')
    const original = fs.readFileSync(cfgPath, 'utf8')
    await T.setConfig({ deferredScreenPayloads: [SCREEN], logJailPayloads: true })
    const logStart = T.serverLogSize()
    try {
      const NAME = fresh('ScrMod')
      const IP = '127.0.0.112'
      const opts = { channels: [SCREEN, DATA] }
      // Cuenta nueva: la mod abre su pantalla al entrar, antes de /register
      let b = await joinOk(NAME, IP, opts)
      await T.expect(b, L.msgWelcome)
      await T.sleep(800)
      T.assert(T.received(b, DATA).includes('login'), `non-screen payload was held: ${JSON.stringify(b.payloads)}`)
      // logJailPayloads: el log dice qué recibe un jugador en la jaula y qué se aplaza
      const logged = T.serverLogSince(logStart)
      T.assert(logged.includes(`payload ${DATA} to unauthenticated ${NAME}`) && logged.includes(`payload ${SCREEN} to unauthenticated ${NAME} (deferred`),
        'logJailPayloads did not log the payloads sent to the jailed player')
      await T.rcon(`datest screen ${NAME} first`)
      await T.rcon(`datest screen ${NAME} last`)
      await T.sleep(500)
      T.assert(T.received(b, SCREEN).length === 0, `screen payloads reached a jailed player: ${T.received(b, SCREEN)}`)
      await T.sleep(300)
      T.send(b, `/register ${PW}`)
      await T.expect(b, L.msgRegistered)
      await T.sleep(800)
      T.assert(JSON.stringify(T.received(b, SCREEN)) === '["last"]', `after /register expected only ["last"], got ${JSON.stringify(T.received(b, SCREEN))}`)
      await logout(b)

      // Cuenta existente: llega tras /login
      b = await joinOk(NAME, IP, opts)
      await T.expect(b, L.msgLoginRequest)
      await T.sleep(800)
      T.assert(T.received(b, SCREEN).length === 0, `screen payload reached a jailed player: ${T.received(b, SCREEN)}`)
      T.send(b, `/login ${PW}`)
      await T.expect(b, L.msgAuthenticated)
      await T.sleep(800)
      T.assert(JSON.stringify(T.received(b, SCREEN)) === '["login"]', `after /login expected ["login"], got ${JSON.stringify(T.received(b, SCREEN))}`)
      await T.quit(b)

      // Sesión restaurada al entrar: llega sin esperar
      b = await joinOk(NAME, IP, opts)
      await T.expect(b, L.msgSessionRestored)
      await T.sleep(800)
      T.assert(JSON.stringify(T.received(b, SCREEN)) === '["login"]', `with a restored session expected ["login"], got ${JSON.stringify(T.received(b, SCREEN))}`)
    } finally {
      fs.writeFileSync(cfgPath, original)
      await T.rcon('directauth reload')
    }
  })

  await test('menus opened by the server wait for /login', async () => {
    const NAME = fresh('MenuMod')
    const IP = '127.0.0.113'
    let b = await register(NAME, IP)
    await logout(b)
    await T.rcon('datest clear')
    b = await joinOk(NAME, IP)
    await T.expect(b, L.msgLoginRequest)
    await T.sleep(500)
    await T.rcon(`datest menu ${NAME} cmd`)
    await T.sleep(800)
    const jailedWindows = b.windows.length
    // Un clic en un botón del menú, sea cual sea su id (como el selector de raza de Tensura)
    for (let id = 1; id <= 3; id++) b._client.write('enchant_item', { windowId: id, enchantment: 3 })
    await T.sleep(500)
    const jailedClicks = (await T.datestLog(NAME)).filter((e) => e.startsWith('button:'))
    T.assert(jailedWindows === 0 && jailedClicks.length === 0, `menu opened for a jailed player (windows ${jailedWindows}, clicks ${jailedClicks})`)
    T.send(b, `/login ${PW}`)
    await T.expect(b, L.msgAuthenticated)
    await T.sleep(800)
    T.assert(b.windows.length === 1, `after /login expected the menu to open once, got ${b.windows.length}`)
    b._client.write('enchant_item', { windowId: b.windows[0], enchantment: 3 })
    await T.sleep(500)
    T.assert((await T.datestLog(NAME)).includes('button:cmd:3'), 'control: button click after /login did not reach the menu')

    // Menú abierto por una mod al entrar
    const NAME2 = fresh('MenuLogin')
    b = await joinOk(NAME2, '127.0.0.114')
    await T.expect(b, L.msgWelcome)
    await T.sleep(800)
    T.assert(b.windows.length === 0, 'menu opened at join reached the jailed player')
    await T.sleep(400)
    T.send(b, `/register ${PW}`)
    await T.expect(b, L.msgRegistered)
    await T.sleep(800)
    T.assert(b.windows.length === 1, `after /register expected the join menu to open once, got ${b.windows.length}`)
  })

  await test('held payloads: unknown ids are never held, the per-connection cap (64 types, 1 MiB) drops the excess, the server stays healthy', async () => {
    const NAME = fresh('ModCap')
    const IP = '127.0.0.117'
    let b = await register(NAME, IP)
    await logout(b)
    const junkLog = async () => (await T.datestLog(NAME)).filter((e) => /^junk\d+$/.test(e))

    // Ids que ninguna mod registró (DiscardedPayload): no se retienen, así que no ocupan el límite
    await T.rcon('datest clear')
    b = await joinOk(NAME, IP)
    await T.expect(b, L.msgLoginRequest)
    for (let i = 0; i < 100; i++) T.sendPayload(b, `directauth_test:unknown${i}`, 'x')
    for (let i = 0; i < 10; i++) T.sendArchPayload(b, junk(i), 'x')
    await T.sleep(1000)
    T.assert((await junkLog()).length === 0, 'payloads of a jailed player ran')
    T.send(b, `/login ${PW}`)
    await T.expect(b, L.msgAuthenticated)
    await T.sleep(800)
    let got = await junkLog()
    T.assert(got.length === 10, `unknown ids took room in the held payloads: after /login ${got.length}/10 known payloads ran (${got})`)
    await logout(b)

    // Más de 64 tipos: se procesan los 64 primeros, el resto se descarta (con un aviso en el log)
    await T.rcon('datest clear')
    const logAt = T.serverLogSize()
    b = await joinOk(NAME, IP)
    await T.expect(b, L.msgLoginRequest)
    for (let i = 0; i < 70; i++) T.sendArchPayload(b, junk(i), 'x')
    await T.sleep(1000)
    T.send(b, `/login ${PW}`)
    await T.expect(b, L.msgAuthenticated)
    await T.sleep(800)
    got = await junkLog()
    T.assert(got.length === 64 && got.every((e, i) => e === `junk${i}`), `expected junk0..junk63 after /login, got ${got.length}: ${got.slice(60)}`)
    T.assert(T.serverLogSince(logAt).includes(`Too many mod payloads from unauthenticated ${NAME}`), 'no warning about the dropped payloads')
    await logout(b)

    // Más de 1 MiB: 40 payloads de ~30 KB (el máximo de un paquete es 32 KB) no caben todos
    await T.rcon('datest clear')
    b = await joinOk(NAME, IP)
    await T.expect(b, L.msgLoginRequest)
    const big = Buffer.alloc(30000, 0x61)
    for (let i = 0; i < 40; i++) T.sendArchPayload(b, junk(i), big)
    await T.sleep(1500)
    await T.expectConnected(b, 0)
    T.send(b, `/login ${PW}`)
    await T.expect(b, L.msgAuthenticated)
    await T.sleep(800)
    got = await junkLog()
    T.assert(got.length >= 30 && got.length <= 34 && got.every((e, i) => e === `junk${i}`), `expected the first ~34 big payloads (1 MiB) after /login, got ${got.length}`)
    // Control positivo: el servidor y la conexión siguen sanos, y lo nuevo llega al momento
    T.sendArchPayload(b, junk(69), 'x')
    await T.sleep(500)
    T.assert((await junkLog()).includes('junk69'), 'control: payload after /login did not run')
    await T.expectConnected(b, 0)
  })

  await test('held payloads run after /login before the deferred menu opens; Fabric extended menus wait too', async () => {
    const NAME = fresh('MenuOrd')
    const IP = '127.0.0.118'
    let b = await register(NAME, IP)
    await logout(b)
    await T.rcon('datest clear')
    b = await joinOk(NAME, IP)
    await T.expect(b, L.msgLoginRequest)
    await T.sleep(500)
    T.sendPayload(b, ACTION, 'beforeMenu')
    await T.sleep(300)
    await T.rcon(`datest menu ${NAME} order`)
    await T.sleep(800)
    let log = await T.datestLog(NAME)
    T.assert(!log.includes('action:beforeMenu') && !log.includes('createMenu:order') && b.windows.length === 0, `ran while jailed: ${log}`)
    T.send(b, `/login ${PW}`)
    await T.expect(b, L.msgAuthenticated)
    await T.sleep(800)
    log = await T.datestLog(NAME)
    const ran = log.indexOf('action:beforeMenu')
    const opened = log.indexOf('createMenu:order')
    T.assert(ran >= 0 && opened >= 0 && ran < opened, `expected the held payload before the deferred menu, got ${log}`)
    T.assert(b.windows.length === 1, `after /login expected the menu to open once, got ${b.windows.length}`)
    await logout(b)

    // Menú de Fabric API con datos extra (ExtendedScreenHandlerFactory): lo abre el payload
    // fabric-screen-handler-api-v1:open_screen, que también espera al /login
    await T.rcon('datest clear')
    b = await joinOk(NAME, IP)
    await T.expect(b, L.msgLoginRequest)
    await T.sleep(500)
    await T.rcon(`datest xmenu ${NAME} ext`)
    await T.sleep(800)
    for (let id = 1; id <= 3; id++) b._client.write('enchant_item', { windowId: id, enchantment: 2 })
    await T.sleep(500)
    log = await T.datestLog(NAME)
    T.assert(b.extendedWindows.length === 0 && !log.some((e) => e.startsWith('button:') || e.startsWith('createMenu:')),
      `extended menu opened for a jailed player (${JSON.stringify(b.extendedWindows)}, ${log})`)
    T.send(b, `/login ${PW}`)
    await T.expect(b, L.msgAuthenticated)
    await T.sleep(800)
    T.assert(b.extendedWindows.length === 1 && b.extendedWindows[0].type === 'directauth_test:extended',
      `after /login expected the extended menu to open once, got ${JSON.stringify(b.extendedWindows)}`)
    b._client.write('enchant_item', { windowId: b.extendedWindows[0].windowId, enchantment: 2 })
    await T.sleep(500)
    T.assert((await T.datestLog(NAME)).includes('button:ext:2'), 'control: button click after /login did not reach the extended menu')

    // Menú extendido abierto por una mod al entrar
    const NAME2 = fresh('XMenuLogin')
    b = await joinOk(NAME2, '127.0.0.119')
    await T.expect(b, L.msgWelcome)
    await T.sleep(800)
    T.assert(b.extendedWindows.length === 0, 'extended menu opened at join reached the jailed player')
    await T.sleep(400)
    T.send(b, `/register ${PW}`)
    await T.expect(b, L.msgRegistered)
    await T.sleep(800)
    T.assert(b.extendedWindows.length === 1, `after /register expected the join menu to open once, got ${b.extendedWindows.length}`)
  })

  await test('channel registration (minecraft:register) works while jailed', async () => {
    const NAME = fresh('ChanReg')
    const IP = '127.0.0.120'
    let b = await register(NAME, IP)
    await logout(b)
    b = await joinOk(NAME, IP)
    await T.expect(b, L.msgLoginRequest)
    await T.sleep(500)
    // Sin declarar el canal, la mod no le envía nada (control de que la prueba mide algo)
    T.assert(/not declared/.test(await T.rcon(`datest data ${NAME} before`)), 'channel already declared')
    // (c:register, el del protocolo común, solo se negocia durante la configuración, antes de la
    // jaula: lo usan todas las entradas con canales, ver join() en lib.js)
    T.registerChannels(b, [DATA])
    await T.sleep(500)
    T.assert(/sent/.test(await T.rcon(`datest data ${NAME} jailed`)), 'minecraft:register sent while jailed was not processed')
    await T.sleep(500)
    T.assert(T.received(b, DATA).includes('jailed'), `payload not received: ${JSON.stringify(b.payloads)}`)
  })

  await test('first-join teleports of other mods are kept, whether they run before or after DirectAuth', async () => {
    const TP = [100.5, -60, 100.5]
    for (const [NAME, IP] of [[fresh('TpFirstA'), '127.0.0.115'], [fresh('TpLastA'), '127.0.0.116']]) {
      const b = await joinOk(NAME, IP)
      await T.expect(b, L.msgWelcome)
      await T.sleep(1500)
      const jailed = await T.posOf(NAME)
      T.assert(T.near(jailed, TP, 1.6), `${NAME}: jailed at ${jailed}, the mod had sent it to ${TP}`)
      T.send(b, `/register ${PW}`)
      await T.expect(b, L.msgRegistered)
      await T.sleep(800)
      const after = await T.posOf(NAME)
      T.assert(T.near(after, TP, 1.6), `${NAME}: after /register at ${after}, expected ${TP}`)
      await T.quit(b)
      await T.waitGone(NAME)
      // Una cuenta que ya existe con un jugador nuevo: /login tampoco lo saca de donde lo puso la mod
      await T.rcon(`directauth uuid ${NAME} ${crypto.randomUUID()}`)
      const again = await joinOk(NAME, IP)
      await T.expect(again, L.msgLoginRequest)
      await T.sleep(800)
      T.send(again, `/login ${PW}`)
      await T.expect(again, L.msgAuthenticated)
      await T.sleep(800)
      T.assert(T.near(await T.posOf(NAME), TP, 1.6), `${NAME}: after /login at ${await T.posOf(NAME)}, expected ${TP}`)
      await T.quit(again)
    }
  })

  await T.closeRcon()
  process.exit(T.summary() ? 1 : 0)
})().catch((e) => { console.error(e); process.exit(2) })
