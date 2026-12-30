// Pruebas que necesitan reiniciar el servidor. Uso: node restart.js <fase>
const fs = require('fs')
const path = require('path')
const crypto = require('crypto')
const T = require('./lib')

const L = T.lang()
const PW = 'secret1'
const phase = process.argv[2]
const POS_FILE = path.join(T.CFG_DIR, 'DirectAuth_positions.json')
const CFG_FILE = path.join(T.CFG_DIR, 'DirectAuth-config.json')
const STATE = path.join(__dirname, 'restart-state.json')

async function joinOk (name, ip, opts) {
  const b = await T.join(name, ip, opts)
  T.assert(b.spawned, `${name} did not spawn (kick: ${b.kickReason})`)
  return b
}
async function register (name, ip) {
  const b = await joinOk(name, ip)
  await T.sleep(1100)
  T.send(b, `/register ${PW}`)
  await T.expect(b, L.msgRegistered)
  return b
}

;(async () => {
  if (phase === 'before-A') {
    // Jugador encerrado con posición guardada, otro autenticado, y un /login en vuelo al parar
    await T.test('before-A: set up players and stop with a /login in flight', async () => {
      let p = await register('Persist', '127.0.0.90')
      await T.rcon('tp Persist 20 -60 20')
      await T.sleep(500)
      T.send(p, '/logout')
      await T.expectKick(p, L.msgLogoutSuccess)
      p = await joinOk('Persist', '127.0.0.90')
      await T.expect(p, L.msgLoginRequest)
      await T.sleep(500)
      const pos = JSON.parse(fs.readFileSync(POS_FILE, 'utf8'))
      T.assert(pos[T.offlineUUID('Persist')], 'position not stored before stop')
      await register('Online1', '127.0.0.91')
      // Cuenta con verificación en dos pasos que aún escribe el código cuando el servidor para
      const t = await register('TfaStop', '127.0.0.102')
      T.db('UPDATE users SET totpSecret = ? WHERE username = ?', ['JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP', 'tfastop'], { write: true })
      T.send(t, '/logout')
      await T.expectKick(t, L.msgLogoutSuccess)
      const t2 = await joinOk('TfaStop', '127.0.0.102')
      await T.expect(t2, L.msgLoginRequest)
      T.send(t2, `/login ${PW}`)
      await T.expect(t2, L.msgTwoFactorCodeRequest)
      const inflight = await register('Inflight', '127.0.0.92')
      T.send(inflight, '/logout')
      await T.expectKick(inflight, L.msgLogoutSuccess)
      const i2 = await joinOk('Inflight', '127.0.0.92')
      await T.expect(i2, L.msgLoginRequest)
      fs.writeFileSync(STATE, JSON.stringify({ logOffset: T.serverLogSize() }))
      i2.chat(`/login ${PW}`)
      fs.writeFileSync(path.join(__dirname, 'console'), 'stop\n')
      await T.sleep(3000)
    })
  } else if (phase === 'after-A') {
    await T.test('after-A: clean shutdown log and stored position survived the restart', async () => {
      const { logOffset } = JSON.parse(fs.readFileSync(STATE, 'utf8'))
      const log = fs.readFileSync(path.join(__dirname, 'server-prev.out')).slice(logOffset).toString('utf8')
      const bad = log.split('\n').filter((l) => /Exception|\/ERROR|Caused by/.test(l) && !/DEBUG/.test(l))
      T.assert(bad.length === 0, 'errors during shutdown:\n' + bad.slice(0, 15).join('\n'))
      const start = log.match(/\[(\d\d:\d\d:\d\d)\].*Stopping the server/)
      const end = log.match(/\[(\d\d:\d\d:\d\d)\][^\n]*Unloading configs type SERVER/)
      console.log('      shutdown:', start && start[1], '->', end && end[1])
      // Parar el servidor no es irse sin el código: ni aviso al dueño ni al admin
      T.assert(T.user('TfaStop').totpMissedAt == null, 'the server stop recorded a missed code for TfaStop')
      T.assert(!/without passing two-step verification/.test(log), 'the server stop logged a missed code')
      const p = await joinOk('Persist', '127.0.0.90')
      await T.expect(p, L.msgLoginRequest)
      T.send(p, `/login ${PW}`)
      await T.expect(p, L.msgAuthenticated)
      await T.sleep(500)
      T.assert(T.near(await T.posOf('Persist'), [20.5, -60, 20.5]), `position lost across restart: ${await T.posOf('Persist')}`)
      const i = await joinOk('Inflight', '127.0.0.92')
      await T.expect(i, new RegExp(`${T.re(L.msgLoginRequest).source}|${T.re(L.msgSessionRestored).source}`))
    })
  } else if (phase === 'before-B') {
    // Ficheros rotos para el próximo arranque (servidor ya parado)
    fs.writeFileSync(POS_FILE, '{"broken": ')
    // Base de datos "de la 1.2.0": sin versión de esquema
    T.db('PRAGMA user_version = 0', [], { write: true })
    const users = T.db('SELECT COUNT(*) AS c FROM users')[0].c
    const good = fs.readFileSync(CFG_FILE, 'utf8')
    fs.writeFileSync(STATE, JSON.stringify({ goodConfig: good, users }))
    fs.writeFileSync(CFG_FILE, '{ "language": "es", "maxLoginAttempts": ')
    const salt = crypto.randomBytes(16)
    const hash = crypto.pbkdf2Sync('legacy9', salt, 10000, 32, 'sha256')
    const legacy = {
      jsonuser: { username: 'jsonuser', passwordHash: salt.toString('base64') + ':' + hash.toString('base64'), isPremium: false, onlineUUID: null },
      broken: null
    }
    fs.writeFileSync(path.join(T.CFG_DIR, 'DirectAuth_users.json'), JSON.stringify(legacy))
    console.log('prepared broken files')
  } else if (phase === 'after-B') {
    await T.test('after-B: corrupt positions moved aside, legacy JSON imported, malformed config untouched', async () => {
      const { goodConfig, users } = JSON.parse(fs.readFileSync(STATE, 'utf8'))
      // Copia automática al actualizar una base de datos de una versión anterior
      const backups = T.dbBackups()
      T.assert(backups.length === 1, `expected one automatic backup, got ${backups}`)
      T.assert(T.schemaVersion() === 4, `schema not upgraded: ${T.schemaVersion()}`)
      const { DatabaseSync } = require('node:sqlite')
      const copy = new DatabaseSync(path.join(T.CFG_DIR, backups[0]), { readOnly: true })
      const copied = copy.prepare('SELECT COUNT(*) AS c FROM users').get().c
      const copyVersion = copy.prepare('PRAGMA user_version').get().user_version
      copy.close()
      T.assert(copied === users && copyVersion === 0, `backup has ${copied}/${users} users, schema ${copyVersion}`)
      const files = fs.readdirSync(T.CFG_DIR)
      T.assert(files.some((f) => f.startsWith('DirectAuth_positions.json.corrupt-')), `no .corrupt file: ${files}`)
      T.assert(files.includes('DirectAuth_users.json.MIGRATED') && !files.includes('DirectAuth_users.json'), `legacy JSON not migrated: ${files}`)
      T.assert(fs.readFileSync(CFG_FILE, 'utf8') === '{ "language": "es", "maxLoginAttempts": ', 'malformed config was overwritten')
      const b = await joinOk('JsonUser', '127.0.0.93')
      await T.expect(b, L.msgLoginRequest) // por defecto en inglés
      T.send(b, '/login legacy9')
      await T.expect(b, L.msgAuthenticated)
      await T.sleep(800)
      T.assert(T.verifiesLikeOldVersions(T.user('JsonUser').passwordHash, 'legacy9'), 'legacy hash not upgraded to the 1.1/1.2 format')
      fs.writeFileSync(CFG_FILE, goodConfig)
      const out = await T.rcon('directauth reload')
      T.assert(T.re(L.msgConfigReloaded).test(out), `reload after fixing: ${out}`)
    })
  } else if (phase === 'downgrade') {
    // Servidor arrancado con una versión anterior (DOWNGRADE_REF) sobre el mismo mundo
    await T.test('downgrade: accounts written by this version still log in on the previous version', async () => {
      const accounts = [
        ['RegA', PW], // registrada con esta versión
        ['OldTen', 'legacy1'], // hash de la 1.0.0 actualizado por esta versión
        ['OldDev', 'legacy1'], // hash de 3 partes normalizado por esta versión
        ['Lock', 'newpass1'], // contraseña cambiada con /directauth resetpass en esta versión
        // Con verificación en dos pasos: la 1.4.0 también pide el código; una anterior no la conoce
        // y solo pide la contraseña
        ['TfaKeep', PW]
      ]
      let ip = 130
      for (const [name, pw] of accounts) {
        const b = await joinOk(name, `127.0.0.${ip++}`)
        await T.expect(b, L.msgLoginRequest)
        T.send(b, `/login ${pw}`)
        if (name === 'TfaKeep') {
          const reply = await T.expect(b, new RegExp(`${T.re(L.msgAuthenticated).source}|${T.re(L.msgTwoFactorCodeRequest).source}`, 's'))
          if (T.re(L.msgTwoFactorCodeRequest).test(reply)) {
            await T.sleep(1100)
            T.send(b, `/2fa ${await T.nextCode(T.user(name).totpSecret)}`)
            await T.expect(b, L.msgAuthenticated)
          }
        } else {
          await T.expect(b, L.msgAuthenticated)
        }
        await T.quit(b)
      }
    })
  } else if (phase === 're-upgrade') {
    await T.test('re-upgrade: back on this version, no new backup and logins still work', async () => {
      T.assert(T.schemaVersion() === 4, `schema ${T.schemaVersion()}`)
      T.assert(T.dbBackups().length === 1, `backups: ${T.dbBackups()}`)
      const b = await joinOk('RegA', '127.0.0.140')
      await T.expect(b, L.msgLoginRequest)
      T.send(b, `/login ${PW}`)
      await T.expect(b, L.msgAuthenticated)
      // La versión anterior no tocó la verificación en dos pasos: vuelve a pedirse el código
      const secret = T.user('TfaKeep').totpSecret
      T.assert(secret, 'TfaKeep lost its two-step verification')
      const k = await joinOk('TfaKeep', '127.0.0.141')
      await T.expect(k, L.msgLoginRequest)
      T.send(k, `/login ${PW}`)
      await T.expect(k, L.msgTwoFactorCodeRequest)
      await T.sleep(1100)
      // El login en la versión anterior (otro proceso de node) pudo gastar ya el código de ahora
      while (Math.floor(Date.now() / 30000) <= (T.user('TfaKeep').totpLastStep ?? 0)) await T.sleep(500)
      T.send(k, `/2fa ${await T.nextCode(secret)}`)
      await T.expect(k, L.msgAuthenticated)
    })
  } else if (phase === 'online-mode') {
    // Servidor online-mode (ONLINE_MODE=true en server.sh): también pasan por la jaula, y Mojang
    // no es un segundo paso, así que twoFactor "everyone" se exige igual
    await T.test('online-mode server: with twoFactor "everyone" a new player stays in the jail until the code', async () => {
      const NAME = 'TfaOnlineSrv'
      await T.premium(NAME, '5c1e3a9f-7b2d-4e61-9a8c-0d4f2b6e1a73')
      await T.setConfig({ twoFactor: 'everyone' })
      try {
        const b = await joinOk(NAME, '127.0.0.103')
        await T.expect(b, L.msgWelcome)
        await T.sleep(1100)
        T.send(b, `/register ${PW}`)
        await T.expect(b, L.msgTwoFactorScanRequired)
        const secret = await T.expectSecret(b)
        T.send(b, '/me jailed_online')
        await T.expect(b, L.msgUseCommands)
        T.send(b, `/2fa ${await T.nextCode(secret)}`)
        await T.expect(b, L.msgTwoFactorEnabled)
        // Control positivo: ya fuera de la jaula
        T.send(b, '/me free_online')
        await T.expect(b, /free_online/)
      } finally {
        await T.setConfig({ twoFactor: 'optional' })
      }
    })
    await T.test('online-mode server: /directauth uuid leaves the operator and whitelist entries where they are', async () => {
      // Aquí la UUID guardada en la cuenta no se usa: el jugador sigue entrando con la de Mojang
      const NAME = 'ListOnlineSrv'
      const MOJANG = crypto.randomUUID(); const OTHER = crypto.randomUUID()
      const listed = (file, uuid) => JSON.parse(fs.readFileSync(path.join(T.RUN, file), 'utf8')).some((e) => e.uuid === uuid)
      await T.premium(NAME, MOJANG)
      let b = await joinOk(NAME, '127.0.0.236')
      await T.expect(b, L.msgWelcome)
      await T.sleep(1100)
      T.send(b, `/register ${PW}`)
      await T.expect(b, L.msgRegistered)
      await T.rcon(`op ${NAME}`)
      await T.rcon(`whitelist add ${NAME}`)
      T.assert(listed('ops.json', MOJANG) && listed('whitelist.json', MOJANG), 'setup: not listed')
      const out = await T.rcon(`directauth uuid ${NAME} ${OTHER}`)
      T.assert(T.re(L.msgAdminUuidChanged).test(out) && !T.re(L.msgAdminUuidLists).test(out), `answer: ${JSON.stringify(out)}`)
      T.assert(T.user(NAME).playerUUID === OTHER, 'the UUID was not stored')
      T.assert(listed('ops.json', MOJANG) && listed('whitelist.json', MOJANG), 'entries taken from the UUID the player joins with')
      T.assert(!listed('ops.json', OTHER) && !listed('whitelist.json', OTHER), 'entries added to a UUID nobody joins with')
      await T.waitGone(NAME)
      await T.sleep(1100)
      b = await joinOk(NAME, '127.0.0.236')
      await T.expect(b, L.msgLoginRequest)
      T.send(b, `/login ${PW}`)
      await T.expect(b, L.msgAuthenticated)
      T.assert(b._client.uuid === MOJANG, `joined as ${b._client.uuid}`)
      T.send(b, '/time set 1800')
      await T.expect(b, /Set the time to 1800/)
    })
  } else if (phase === 'tr') {
    await T.test('turkish locale: legacy rows lowercased with the system locale are still found', async () => {
      const lc = await T.rcon('directauth reload')
      const salt = crypto.randomBytes(16)
      const hash = crypto.pbkdf2Sync('legacy7', salt, 100000, 32, 'sha256')
      // Fila como la habría escrito una versión antigua en un servidor turco: "IVAN".toLowerCase() = "ıvan"
      T.db('INSERT INTO users(username, passwordHash, isPremium) VALUES(?, ?, 0)', ['ıvan', salt.toString('base64') + ':' + hash.toString('base64')], { write: true })
      for (const name of ['IVAN', 'Ivan']) {
        const b = await joinOk(name, '127.0.0.97')
        await T.expect(b, L.msgLoginRequest)
        T.send(b, '/login legacy7')
        await T.expect(b, L.msgAuthenticated)
        await T.sleep(800)
        T.send(b, '/logout')
        await T.expectKick(b, L.msgLogoutSuccess)
      }
      const rows = T.db("SELECT username, passwordHash FROM users WHERE username IN ('ıvan', 'ivan')")
      T.assert(rows.length === 1 && rows[0].username === 'ıvan' && T.verifiesLikeOldVersions(rows[0].passwordHash, 'legacy7'), `rows: ${JSON.stringify(rows)}`)
      // Una cuenta nueva con 'I' se guarda con Locale.ROOT y se encuentra con cualquier mayúscula
      const g = await joinOk('IGOR', '127.0.0.98')
      await T.sleep(1100)
      T.send(g, `/register ${PW}`)
      await T.expect(g, L.msgRegistered)
      T.assert(T.user('igor'), 'IGOR not stored as "igor"')
      await T.quit(g)
      const g2 = await joinOk('igor', '127.0.0.99')
      await T.expect(g2, L.msgLoginRequest)
      await T.sleep(1100)
      T.send(g2, `/register ${PW}`)
      await T.expect(g2, L.errAlreadyRegistered)
    })
  }
  await T.closeRcon()
  process.exit(T.summary() ? 1 : 0)
})().catch((e) => { console.error(e); process.exit(2) })
