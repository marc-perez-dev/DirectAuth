// Helpers para los smoke tests de DirectAuth: bots Mineflayer, RCON, SQLite y ficheros del mundo
const net = require('net')
const http = require('http')
const fs = require('fs')
const path = require('path')
const mineflayer = require('mineflayer')
const { Rcon } = require('rcon-client')
const { DatabaseSync } = require('node:sqlite')

// Directorio de juego propio del smoke test (ver server.sh)
const RUN = path.resolve(__dirname, '../../runs/smoke-test-fabric')
const WORLD = path.join(RUN, 'world')
const CFG_DIR = path.join(WORLD, 'serverconfig')
const CFG = path.join(CFG_DIR, 'DirectAuth-config.json')
const DB = path.join(CFG_DIR, 'directauth.db')
const SERVER_LOG = path.join(__dirname, 'server.out')

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const strip = (s) => String(s).replace(/§./g, '')

function lang () {
  return JSON.parse(fs.readFileSync(path.join(CFG_DIR, 'DirectAuth-lang-en.json'), 'utf8'))
}

/** Convierte un mensaje del fichero de idioma en una RegExp (sin colores, %d/%s comodín). */
function re (template) {
  const parts = strip(template).split(/%[ds]/).map((p) => p.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'))
  return new RegExp(parts.join('.*?'), 's')
}

function textOf (reason) {
  if (reason == null) return ''
  if (typeof reason === 'string') {
    try { return textOf(JSON.parse(reason)) } catch { return strip(reason) }
  }
  if (typeof reason === 'object') {
    // Componente de chat (JSON o NBT simplificado)
    if (reason.type && reason.value !== undefined) return textOf(reason.value)
    let out = ''
    if (reason.text !== undefined) out += textOf(reason.text)
    if (reason[''] !== undefined) out += textOf(reason[''])
    if (Array.isArray(reason)) return reason.map(textOf).join('')
    if (reason.extra) out += textOf(reason.extra)
    if (reason.translate) out += reason.translate
    return strip(out)
  }
  return strip(String(reason))
}

/** Lo que se copia al hacer clic en un componente de chat, o null. */
function clipboardOf (json) {
  if (json == null || typeof json !== 'object') return null
  if (json.clickEvent && json.clickEvent.action === 'copy_to_clipboard') return json.clickEvent.value
  for (const child of json.extra || []) {
    const found = clipboardOf(child)
    if (found) return found
  }
  return null
}

const bots = new Set()

/**
 * Conecta un bot. Resuelve cuando aparece en el mundo o cuando lo echan.
 * bot.msgs: mensajes recibidos (sin colores). bot.kickReason: texto del kick (o null).
 */
function join (username, ip = '127.0.0.1', { timeout = 20000, options = {}, channels = [] } = {}) {
  return new Promise((resolve, reject) => {
    const bot = mineflayer.createBot({
      username,
      host: '127.0.0.1',
      port: 25565,
      version: '1.21.1',
      auth: 'offline',
      hideErrors: true,
      connect: (client) => client.setSocket(net.connect({ host: '127.0.0.1', port: 25565, localAddress: ip })),
      ...options
    })
    bot.ip = ip
    bot.logOffset = serverLogSize()
    bot.msgs = []
    bot.mark = 0
    bot.kickReason = null
    bot.connected = true
    bot.spawned = false
    bots.add(bot)
    bot.payloads = []
    bot.windows = []
    bot.extendedWindows = []
    bot.playerInfo = []
    // Lo que vanilla envía al entrar (paquete de login, posiciones, entidades), desde el primer paquete
    bot.loginPacket = null
    bot.positions = []
    bot.entitySpawns = []
    bot._client.on('login', (p) => { bot.loginPacket = p })
    bot._client.on('position', (p) => bot.positions.push(p))
    bot._client.on('spawn_entity', (p) => bot.entitySpawns.push(p))
    // Canales de juego de mods que el cliente dice soportar, como un cliente de Fabric con la mod:
    // sin esto las mods (ServerPlayNetworking.canSend) no le envían esos paquetes. Fabric API solo
    // acepta los canales de juego durante la configuración con el protocolo común entre loaders:
    // el cliente declara c:version y c:register (minecraft:register), el servidor le envía su
    // c:version y su c:register, y el cliente responde con la versión y sus canales de juego.
    if (channels.length) {
      bot._client.on('state', (state) => {
        if (state === 'configuration') bot._client.write('custom_payload', { channel: 'minecraft:register', data: Buffer.from('c:version\0c:register') })
      })
      bot._client.on('custom_payload', (p) => {
        if (bot._client.state !== 'configuration') return
        // Array de enteros (VarInt longitud + VarInt cada uno): solo la versión 1
        if (p.channel === 'c:version') bot._client.write('custom_payload', { channel: 'c:version', data: Buffer.concat([varInt(1), varInt(1)]) })
        if (p.channel === 'c:register') {
          bot._client.write('custom_payload', {
            channel: 'c:register',
            data: Buffer.concat([varInt(1), writeString('play'), varInt(channels.length), ...channels.map(writeString)])
          })
        }
      })
    }
    bot._client.on('custom_payload', (p) => {
      if (p.channel.startsWith('directauth_test:')) bot.payloads.push({ channel: p.channel, value: readString(p.data) })
      // Menús con datos extra de Fabric API (ExtendedScreenHandlerFactory): id del tipo (String),
      // syncId (Fabric lo escribe con writeByte, sin signo hasta 255), título...
      if (p.channel === 'fabric-screen-handler-api-v1:open_screen') {
        const type = readVarInt(p.data, 0)
        const end = type.offset + type.value
        bot.extendedWindows.push({ type: p.data.slice(type.offset, end).toString('utf8'), windowId: p.data.readUInt8(end) })
      }
    })
    bot._client.on('open_window', (p) => bot.windows.push(p.windowId))
    bot._client.on('player_info', (p) => bot.playerInfo.push(p))
    bot.copies = [] // lo que copia al portapapeles un clic en cada mensaje (o null), con el mismo índice que msgs
    bot.on('message', (m) => { bot.msgs.push(strip(m.toString())); bot.copies.push(clipboardOf(m.json)) })
    bot.on('kicked', (reason) => { bot.kickReason = textOf(reason) })
    // Se guardan para explicar una desconexión sin motivo (ver expectKick)
    bot.on('error', (e) => { bot.lastError = e })
    bot.on('end', (reason) => { bot.connected = false; bot.endReason = reason; bots.delete(bot) })
    const timer = setTimeout(() => reject(new Error(`${username}: no spawn in ${timeout}ms`)), timeout)
    bot.once('spawn', () => { bot.spawned = true; clearTimeout(timer); resolve(bot) })
    // Un jugador que entra muerto no recibe 'spawn' hasta reaparecer
    const onDead = () => { if (bot.spawned || bot.health > 0) return; bot.spawned = true; bot.joinedDead = true; clearTimeout(timer); resolve(bot) }
    bot.on('death', onDead)
    bot.on('health', onDead)
    bot._client.on('update_health', (p) => { if (p.health <= 0) { bot.health = 0; onDead() } })
    bot.once('end', () => { clearTimeout(timer); resolve(bot) })
  })
}

// --- Paquetes de mods (mod directauth_test, ver src/testmod) ---
// Los payloads de prueba son un String con la codificación de ByteBufCodecs.STRING_UTF8
function writeString (s) {
  const body = Buffer.from(s, 'utf8')
  return Buffer.concat([varInt(body.length), body])
}
/** VarInt de Minecraft desde `offset`: { value, offset } (offset tras el VarInt). */
function readVarInt (buf, offset) {
  let value = 0; let shift = 0; let i = offset
  for (;;) {
    if (i >= buf.length || shift > 28) throw new Error(`bad VarInt at ${offset}`)
    const b = buf[i++]
    value |= (b & 0x7f) << shift
    if (!(b & 0x80)) break
    shift += 7
  }
  return { value, offset: i }
}
function readString (buf) {
  const len = readVarInt(buf, 0)
  return buf.slice(len.offset, len.offset + len.value).toString('utf8')
}
/** Envía al servidor un payload de mod (como lo haría el cliente de otra mod). */
function sendPayload (bot, channel, value) {
  bot._client.write('custom_payload', { channel, data: writeString(value) })
}
/**
 * Declara canales en mitad del juego con minecraft:register, como un cliente vanilla o uno que
 * registra canales tarde (Fabric API lo admite también en juego).
 */
function registerChannels (bot, channels) {
  bot._client.write('custom_payload', { channel: 'minecraft:register', data: Buffer.from(channels.join('\0')) })
}
/**
 * Envía un mensaje como Architectury en Fabric 1.21.1: un tipo de payload por id de mensaje y el
 * mensaje ya codificado dentro, como array de bytes (longitud VarInt).
 */
function sendArchPayload (bot, channel, value) {
  const message = typeof value === 'string' ? writeString(value) : value
  bot._client.write('custom_payload', { channel, data: Buffer.concat([varInt(message.length), message]) })
}
function varInt (n) {
  const out = []
  do { let b = n & 0x7f; n >>>= 7; if (n) b |= 0x80; out.push(b) } while (n)
  return Buffer.from(out)
}
/** Valores recibidos por un canal de prueba (p. ej. 'directauth_test:screen'). */
const received = (bot, channel) => bot.payloads.filter((p) => p.channel === channel).map((p) => p.value)
/** Lo que el mod de pruebas anotó para un jugador: ['action:a1', 'hello:x', 'button:tag:3', ...] */
async function datestLog (name) {
  const r = await rcon(`datest log ${name}`)
  const m = r.match(/\[(.*)\]\s*$/s)
  return m && m[1] ? m[1].split(',') : []
}

/** Envía un comando o mensaje y marca el punto desde el que se esperan respuestas. */
function send (bot, text) {
  bot.mark = bot.msgs.length
  bot.chat(text)
}

async function expect (bot, pattern, timeout = 6000) {
  const rx = pattern instanceof RegExp ? pattern : re(pattern)
  const start = Date.now()
  while (Date.now() - start < timeout) {
    const found = bot.msgs.slice(bot.mark).find((m) => rx.test(m))
    if (found) return found
    if (!bot.connected) break
    await sleep(50)
  }
  throw new Error(`${bot.username}: expected message ${rx} — got ${JSON.stringify(bot.msgs.slice(bot.mark))}${bot.kickReason ? ' kicked: ' + bot.kickReason : ''}`)
}

/**
 * La clave que enseña /2fa (desde la última marca): la copia un clic en el botón y se ve al pasar el
 * ratón. En el texto no puede estar: el cliente guarda el chat en su log.
 */
async function expectSecret (bot, timeout = 6000) {
  const start = Date.now()
  while (Date.now() - start < timeout && bot.connected) {
    const secret = bot.copies.slice(bot.mark).find((c) => /^[A-Z2-7]{32}$/.test(c || ''))
    if (secret) {
      const shown = bot.msgs.find((m) => m.replace(/ /g, '').includes(secret))
      if (shown) throw new Error(`${bot.username}: the 2FA key is in the chat text: "${shown}"`)
      return secret
    }
    await sleep(50)
  }
  throw new Error(`${bot.username}: no 2FA key to copy in ${JSON.stringify(bot.msgs.slice(bot.mark))}`)
}

/** Comprueba que NO llega un mensaje que case durante `ms`. */
async function expectNo (bot, pattern, ms = 1500) {
  const rx = pattern instanceof RegExp ? pattern : re(pattern)
  await sleep(ms)
  const found = bot.msgs.slice(bot.mark).find((m) => rx.test(m))
  if (found) throw new Error(`${bot.username}: unexpected message "${found}"`)
}

async function expectKick (bot, pattern, timeout = 6000) {
  const rx = pattern instanceof RegExp ? pattern : re(pattern)
  const start = Date.now()
  while (bot.connected && Date.now() - start < timeout) await sleep(50)
  if (bot.connected) throw new Error(`${bot.username}: expected kick ${rx}, still connected`)
  // Si el servidor cierra mientras el bot aún le envía paquetes (un kick justo al entrar), el
  // cierre llega como reset y Linux descarta lo recibido sin leer, el paquete del kick incluido:
  // entonces cuenta el motivo con el que el servidor lo echó, según su log
  if (!bot.kickReason && bot.username && ['ECONNRESET', 'EPIPE'].includes(bot.lastError?.code)) bot.kickReason = await kickReasonInLog(bot)
  // Rechazado en el login, antes de tener nombre: a veces la librería del bot da la conexión por
  // cerrada sin haber leído el motivo, que sí ha llegado a su socket (28 de 400 veces, sin error)
  if (!bot.kickReason && !bot.username) bot.kickReason = await loginKickInLog(bot)
  if (!rx.test(bot.kickReason || '')) throw new Error(`${bot.username}: kick reason "${bot.kickReason}" does not match ${rx} (end: ${bot.endReason}, error: ${bot.lastError})`)
  return bot.kickReason
}

/** Motivo con el que el servidor rechazó un login desde la IP del bot ("Disconnecting /ip:puerto: …"), o null. */
async function loginKickInLog (bot) {
  const rx = new RegExp(`\\]: Disconnecting /${bot.ip.replace(/\./g, '\\.')}:\\d+: ([\\s\\S]*?)(?=\\n\\[|$)`, 'g')
  for (let i = 0; i < 20; i++) {
    const found = [...strip(serverLogSince(bot.logOffset > serverLogSize() ? 0 : bot.logOffset)).matchAll(rx)].pop()
    if (found) return found[1].trim()
    await sleep(100)
  }
  return null
}

async function kickReasonInLog (bot) {
  const name = bot.username.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
  // "<nombre> lost connection: …" en juego; en el login, el GameProfile (…name=<nombre>,…) y la IP.
  // El nombre exacto: Notch no debe tomar la línea de Notch#
  const rx = new RegExp(`\\]: (?:${name}|[^\\n]*?name=${name},[^\\n]*?) lost connection: ([\\s\\S]*?)(?=\\n\\[|$)`, 'g')
  for (let i = 0; i < 20; i++) {
    // Si el servidor se reinició después de entrar el bot, el log empieza de nuevo
    const found = [...strip(serverLogSince(bot.logOffset > serverLogSize() ? 0 : bot.logOffset)).matchAll(rx)].pop()
    if (found) return found[1].trim()
    await sleep(100)
  }
  return null
}

async function expectConnected (bot, ms = 1000) {
  await sleep(ms)
  if (!bot.connected) throw new Error(`${bot.username}: was disconnected (${bot.kickReason})`)
}

async function quit (bot) {
  if (!bot || !bot.connected) return
  const ended = new Promise((r) => bot.once('end', r))
  bot.quit()
  await Promise.race([ended, sleep(3000)])
}

/** Espera a que el servidor procese la salida (y guarde los datos del jugador): ya no sale en /list. */
async function waitGone (name) {
  const online = async () => (await rcon('list')).replace(/^[^:]*:/, '').split(',').map((n) => n.trim())
  for (let i = 0; i < 50 && (await online()).includes(name); i++) await sleep(100)
}

async function quitAll () {
  await Promise.all([...bots].map(quit))
  await sleep(300)
}

// --- RCON ---
let rconClient = null
async function rcon (cmd) {
  if (!rconClient) {
    // Los comandos de admin de DirectAuth esperan su resultado hasta 30 s (MixinRconConsoleSource):
    // con los 2 s por defecto de rcon-client, una consulta lenta a Mojang hace fallar la prueba
    rconClient = await Rcon.connect({ host: '127.0.0.1', port: 25575, password: 'smoketest', timeout: 35000 })
  }
  return strip(await rconClient.send(cmd))
}
async function closeRcon () { if (rconClient) await rconClient.end().catch(() => {}); rconClient = null }

// --- Servidor de sesión de Mojang falso (server.sh le pasa al servidor minecraft.api.session.host) ---
// Responde a hasJoined como Mojang para los nombres dados con premium(): así un bot sin cuenta
// entra como premium. El resto recibe 204, como un cliente que no ha entrado con su cuenta.
const SESSION_PORT = 25580
const premiumProfiles = new Map()
// Consultas hasJoined recibidas por nombre (en minúsculas)
const hasJoinedCount = new Map()
let sessionServer = null
/**
 * El próximo login de {@code name} lo confirma Mojang con esta UUID. Devuelve la skin que llevará.
 * Con delayMs, la respuesta tarda eso (para hacer algo mientras ese login espera a Mojang).
 */
async function premium (name, id, { delayMs = 0 } = {}) {
  const textures = Buffer.from(JSON.stringify({ timestamp: Date.now(), profileId: id.replace(/-/g, ''), profileName: name, textures: {} })).toString('base64')
  premiumProfiles.set(name.toLowerCase(), { profile: { id: id.replace(/-/g, ''), name, properties: [{ name: 'textures', value: textures }] }, delayMs })
  if (!sessionServer) {
    const server = http.createServer((req, res) => {
      const url = new URL(req.url, 'http://localhost')
      const name = String(url.searchParams.get('username')).toLowerCase()
      const entry = url.pathname === '/session/minecraft/hasJoined' && premiumProfiles.get(name)
      if (url.pathname === '/session/minecraft/hasJoined') hasJoinedCount.set(name, (hasJoinedCount.get(name) || 0) + 1)
      const answer = () => {
        res.writeHead(entry ? 200 : 204, { 'content-type': 'application/json' })
        res.end(entry ? JSON.stringify(entry.profile) : undefined)
      }
      if (entry && entry.delayMs) setTimeout(answer, entry.delayMs); else answer()
    })
    // Solo se guarda si escucha: si el puerto está ocupado, cada premium() vuelve a fallar con el error
    await new Promise((resolve, reject) => server.once('error', reject).listen(SESSION_PORT, '127.0.0.1', resolve))
    server.unref()
    sessionServer = server
  }
  return textures
}
const notPremium = (name) => premiumProfiles.delete(name.toLowerCase())
/** Cuántas veces ha preguntado el servidor a Mojang (hasJoined) por este nombre. */
const hasJoinedRequests = (name) => hasJoinedCount.get(name.toLowerCase()) || 0

// --- SQLite (solo lectura salvo que se pida) ---
function db (sql, params = [], { write = false } = {}) {
  const conn = new DatabaseSync(DB, { readOnly: !write })
  try {
    const stmt = conn.prepare(sql)
    return write ? stmt.run(...params) : stmt.all(...params)
  } finally {
    conn.close()
  }
}
const user = (name) => db('SELECT * FROM users WHERE username = ?', [name.toLowerCase()])[0]

// --- Config ---
function readConfig () { return JSON.parse(fs.readFileSync(CFG, 'utf8')) }
async function setConfig (patch) {
  const cfg = { ...readConfig(), ...patch }
  fs.writeFileSync(CFG, JSON.stringify(cfg, null, 2))
  const out = await rcon('directauth reload')
  return out
}

// UUID offline como la calcula vanilla (MD5 de "OfflinePlayer:<nombre>", versión 3)
function offlineUUID (name) {
  const md5 = require('crypto').createHash('md5').update('OfflinePlayer:' + name, 'utf8').digest()
  md5[6] = (md5[6] & 0x0f) | 0x30
  md5[8] = (md5[8] & 0x3f) | 0x80
  const h = md5.toString('hex')
  return `${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20)}`
}

function serverLogSince (offset) {
  const buf = fs.readFileSync(SERVER_LOG)
  return buf.slice(offset).toString('utf8')
}
const serverLogSize = () => fs.statSync(SERVER_LOG).size

// --- Runner ---
const results = []
// Una prueba atascada (un bot que espera algo que no llega) falla en vez de colgar la batería
const TEST_TIMEOUT = 180000
async function test (name, fn) {
  const t0 = Date.now()
  let timer
  try {
    await Promise.race([fn(), new Promise((resolve, reject) => {
      timer = setTimeout(() => reject(new Error(`timed out after ${TEST_TIMEOUT / 1000}s`)), TEST_TIMEOUT)
    })])
    results.push({ name, ok: true })
    console.log(`PASS  ${name} (${Date.now() - t0}ms)`)
  } catch (e) {
    results.push({ name, ok: false, error: e.message })
    console.log(`FAIL  ${name}: ${e.message}`)
  } finally {
    clearTimeout(timer)
    await quitAll()
  }
}
function summary () {
  const failed = results.filter((r) => !r.ok)
  console.log(`\n${results.length - failed.length}/${results.length} passed`)
  return failed.length
}

function assert (cond, msg) { if (!cond) throw new Error(msg) }

// --- Estado de jugadores vía RCON ---
async function posOf (name) {
  const r = await rcon(`data get entity ${name} Pos`)
  const m = r.match(/\[(-?[\d.E-]+)d, (-?[\d.E-]+)d, (-?[\d.E-]+)d\]/)
  return m ? m.slice(1).map(Number) : null
}
async function dimOf (name) {
  const r = await rcon(`data get entity ${name} Dimension`)
  const m = r.match(/"([^"]+)"/)
  return m ? m[1] : r
}
async function countItem (name, item) {
  const r = await rcon(`clear ${name} ${item} 0`)
  const m = r.match(/Found (\d+)/)
  return m ? Number(m[1]) : 0
}
/** Verifica un hash como lo hacen DirectAuth 1.1/1.2 (salt:hash, 100k iteraciones): si pasa, volver a esas versiones no deja al jugador fuera. */
function verifiesLikeOldVersions (storedHash, password) {
  const parts = String(storedHash).split(':')
  if (parts.length !== 2) return false
  const expected = Buffer.from(parts[1], 'base64')
  const actual = require('crypto').pbkdf2Sync(password, Buffer.from(parts[0], 'base64'), 100000, 32, 'sha256')
  return expected.length === actual.length && expected.equals(actual)
}

// --- Verificación en dos pasos: el bot hace de app de autenticación (RFC 6238, SHA1, 30 s, 6 dígitos) ---
const B32 = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567'
function base32Decode (s) {
  let bits = 0; let value = 0; const out = []
  for (const c of s.replace(/[\s=]/g, '').toUpperCase()) {
    value = ((value << 5) | B32.indexOf(c)) & 0xffff; bits += 5
    if (bits >= 8) { out.push((value >>> (bits - 8)) & 0xff); bits -= 8 }
  }
  return Buffer.from(out)
}
const stepNow = () => Math.floor(Date.now() / 30000)
function totpAt (secret, step) {
  const counter = Buffer.alloc(8)
  counter.writeBigUInt64BE(BigInt(step))
  const h = require('crypto').createHmac('sha1', base32Decode(secret)).update(counter).digest()
  const o = h[h.length - 1] & 0x0f
  return String((h.readUInt32BE(o) & 0x7fffffff) % 1000000).padStart(6, '0')
}
// Último paso usado por secreto: el servidor no acepta dos veces el mismo paso (ni uno anterior)
const usedSteps = new Map()
/**
 * Código válido que no se ha usado: el del paso actual o, si ya se usó, el siguiente (el servidor
 * acepta ±1 paso). Solo espera si ya se usaron los dos. Marca el paso como usado.
 */
async function nextCode (secret) {
  const want = Math.max((usedSteps.get(secret) ?? -Infinity) + 1, stepNow())
  while (want > stepNow() + 1) await sleep(250)
  usedSteps.set(secret, want)
  return totpAt(secret, want)
}
/** Código de 6 dígitos que no vale ahora (distinto de los de la ventana ±1). */
function wrongCode (secret) {
  const valid = [-1, 0, 1].map((d) => totpAt(secret, stepNow() + d))
  let c = 123456
  while (valid.includes(String(c))) c++
  return String(c)
}

/** Fichero guardado del jugador (playerdata/<uuid>.dat), simplificado: { Pos: [x, y, z], Dimension, ... }. */
async function playerFile (uuid) {
  const nbt = require('prismarine-nbt') // dependencia de mineflayer
  const { parsed } = await nbt.parse(fs.readFileSync(path.join(WORLD, 'playerdata', `${uuid}.dat`)))
  return nbt.simplify(parsed)
}

function schemaVersion () {
  return db('PRAGMA user_version')[0].user_version
}
const dbBackups = () => fs.readdirSync(CFG_DIR).filter((f) => /^directauth-backup-.*\.db$/.test(f))

function near (a, b, tol = 1.5) {
  return a && b && Math.abs(a[0] - b[0]) <= tol && Math.abs(a[1] - b[1]) <= tol && Math.abs(a[2] - b[2]) <= tol
}

module.exports = {
  RUN, WORLD, CFG_DIR, sleep, strip, lang, re, join, send, expect, expectSecret, expectNo, expectKick, expectConnected,
  quit, quitAll, waitGone, rcon, closeRcon, db, user, readConfig, setConfig, offlineUUID, serverLogSince, serverLogSize,
  test, summary, assert, posOf, dimOf, countItem, near, verifiesLikeOldVersions, schemaVersion, dbBackups,
  sendPayload, received, datestLog, premium, notPremium, hasJoinedRequests, totpAt, nextCode, wrongCode, playerFile,
  registerChannels, sendArchPayload
}
