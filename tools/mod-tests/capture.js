// Lo que el cliente recibe de verdad: un proxy TCP entre el cliente y el servidor de pruebas que
// busca, en los paquetes que llegan antes de identificarse, la dimensión y las coordenadas donde el
// jugador salió. El escenario lo pide en mods.json con "capture": { dimension, x, z } (coordenadas
// que no puedan salir por casualidad) y run.js arranca el servidor sin compresión; sin cifrado
// (online-mode=false), los paquetes van tal cual.
'use strict'
const net = require('net')

/** Lee un VarInt en offset: [valor, bytes] o null si está incompleto. */
function varInt (buf, offset) {
  let value = 0
  for (let i = 0; i < 5; i++) {
    if (offset + i >= buf.length) return null
    const b = buf[offset + i]
    value |= (b & 0x7f) << (7 * i)
    if (!(b & 0x80)) return [value, i + 1]
  }
  throw new Error('bad VarInt: is compression on?')
}

/** Separa un flujo en paquetes (VarInt de longitud + contenido). */
function framer (onFrame) {
  let pending = Buffer.alloc(0)
  return (chunk) => {
    pending = pending.length ? Buffer.concat([pending, chunk]) : chunk
    for (;;) {
      const head = varInt(pending, 0)
      if (!head || pending.length < head[0] + head[1]) return
      onFrame(pending.subarray(head[1], head[1] + head[0]))
      pending = pending.subarray(head[0] + head[1])
    }
  }
}

const near = (value, target, margin) => Math.abs(value - target) <= margin

/**
 * Coordenadas del sitio real en un paquete, en cualquiera de los formatos del protocolo: par de
 * doubles, BlockPos o SectionPos empaquetadas en un long, y par de enteros (VarInt o fijos) de chunk
 * o de bloque. Siempre x y z a la vez: una sola aparecería por azar en los datos de los chunks.
 */
function findPlace (frame, { x, z }) {
  const chunkX = Math.floor(x / 16)
  const chunkZ = Math.floor(z / 16)
  for (let i = 0; i + 8 <= frame.length; i++) {
    if (near(frame.readDoubleBE(i), x, 16)) {
      for (let j = i + 8; j <= i + 32 && j + 8 <= frame.length; j++) {
        if (near(frame.readDoubleBE(j), z, 16)) return 'doubles'
      }
    }
    const high = frame.readInt32BE(i)
    const low = frame.readUInt32BE(i + 4)
    if (near(high >> 6, x, 80) && near(((high & 0x3f) << 26 | low >>> 6) >> 6, z, 80)) return 'packed block position'
    if (near(high >> 10, chunkX, 6) && near(((high & 0x3ff) << 22 | low >>> 10) >> 10, chunkZ, 6)) return 'packed section position'
    if (near(high, chunkX, 6) && near(low | 0, chunkZ, 6)) return 'chunk'
    if (near(high, x, 80) && near(low | 0, z, 80)) return 'block'
  }
  for (let i = 0; i < frame.length; i++) {
    const first = tryVarInt(frame, i)
    if (!first || !near(first[0], chunkX, 6)) continue
    const second = tryVarInt(frame, i + first[1])
    if (second && near(second[0], chunkZ, 6)) return 'chunk (VarInt)'
  }
  return null
}

/** Como varInt, en mitad de datos que pueden no serlo. */
function tryVarInt (buf, offset) {
  try { return varInt(buf, offset) } catch { return null }
}

function count (frame, text) {
  let n = 0
  for (let i = frame.indexOf(text); i >= 0; i = frame.indexOf(text, i + 1)) n++
  return n
}

/** Proxy en listenPort hacia targetPort. results() da las comprobaciones, como las del escenario. */
async function startCapture (listenPort, targetPort, target) {
  const connections = []
  const server = net.createServer((client) => {
    const upstream = net.connect(targetPort, '127.0.0.1')
    const conn = { registers: false, identified: false, joined: false, frames: 0, before: [], placeAfter: null }
    connections.push(conn)
    const fromServer = framer((frame) => {
      const id = varInt(frame, 0)[0]
      if (!conn.identified) conn.frames++
      const names = count(frame, target.dimension)
      const place = findPlace(frame, target)
      if (conn.identified) conn.placeAfter ||= place
      else if (names || place) conn.before.push({ id, size: frame.length, names, place })
    })
    const fromClient = framer((frame) => {
      const text = frame.toString('latin1')
      if (text.includes('register ')) conn.registers = conn.identified = true
      else if (text.includes('login ')) conn.identified = true
    })
    client.on('data', (chunk) => { fromClient(chunk); upstream.write(chunk) })
    upstream.on('data', (chunk) => { fromServer(chunk); client.write(chunk) })
    for (const [a, b] of [[client, upstream], [upstream, client]]) {
      a.on('close', () => b.destroy())
      a.on('error', () => b.destroy())
    }
  })
  await new Promise((resolve, reject) => server.once('error', reject).listen(listenPort, '127.0.0.1', resolve))

  /**
   * El paquete de login nombra todas las dimensiones del servidor (y los registros y los comandos
   * pueden hacerlo): lo normal es lo que recibió la cuenta al entrar por primera vez, sin haber
   * estado nunca allí. Cada paquete que la nombre más veces que entonces la delata.
   */
  function results () {
    const first = connections.find((c) => c.registers)
    const usual = new Map()
    for (const f of first ? first.before : []) usual.set(f.id, Math.max(usual.get(f.id) || 0, f.names))
    // Una entrada en la jaula recibe cientos de paquetes; un simple ping de la lista de servidores, no
    const jailed = connections.filter((c) => c !== first && c.frames > 50)
    const leaks = jailed.flatMap((c, i) => c.before
      .filter((f) => f.place || f.names > (usual.get(f.id) || 0))
      .map((f) => `join ${i + 1}: packet 0x${f.id.toString(16)} (${f.size} bytes): ${f.place || `names ${target.dimension} ${f.names} times`}`))
    const frames = jailed.reduce((n, c) => n + c.frames, 0)
    return [
      { check: `(capture) nothing about the real place in ${frames} packets of ${jailed.length} jailed joins`, ok: jailed.length > 0 && !!first && !leaks.length, detail: leaks.slice(0, 10).join('; ') },
      { check: '(capture) positive control: the real place is found after /login', ok: jailed.some((c) => c.identified && c.placeAfter), detail: 'not found in any connection' }
    ]
  }
  return { results, close: () => server.close() }
}

module.exports = { startCapture, findPlace }
