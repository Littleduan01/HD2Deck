// Two test profiles on an isolated Youer fixture only. No production credentials.
// Dependencies tested with minecraft-protocol 1.68.0 and minecraft-data 3.119.0.
const assert = require('node:assert/strict')
const mc = require('minecraft-protocol')
const data = require('minecraft-data')('1.21.1')
// The fixture is a hybrid core. Treat its unrelated recipe stream as opaque.
data.protocol.play.toClient.types.packet_declare_recipes = ['container', [{ name: 'recipes', type: 'restBuffer' }]]

function board (username) {
  return new Promise((resolve, reject) => {
    const client = mc.createClient({ host: '127.0.0.1', port: 26506, username, auth: 'offline', version: '1.21.1' })
    const positions = []
    const ids = new Set()
    const visible = new Map()
    const doors = new Map()
    let world, done
    const timeout = setTimeout(() => client.end('timeout'), 30000)
    client.on('error', reject)
    client.on('ping', p => client.write('pong', { id: p.id }))
    client.on('chunk_batch_finished', () => client.write('chunk_batch_received', { chunksPerTick: 18 }))
    client.on('login', p => {
      world = p.worldState.name
      done = setTimeout(() => client.end('observed'), 11000)
    })
    client.on('position', p => {
      client.write('teleport_confirm', { teleportId: p.teleportId })
      client.write('position_look', { ...p, onGround: true })
      positions.push(p)
    })
    client.on('spawn_entity', p => {
      const type = data.entities[p.type]?.name
      if (type === 'player') reject(new Error('Saw another player in ' + world))
      if (!['item_display', 'block_display'].includes(type)) return
      ids.add(p.objectUUID)
      visible.set(p.entityId, type)
      if (p.x === 66.5 && p.y === 71 && p.z === 100.5) {
        doors.set(p.entityId, { z: p.z, min: p.z, max: p.z })
      }
    })
    client.on('entity_destroy', p => {
      for (const id of p.entityIds) {
        visible.delete(id)
        doors.delete(id)
      }
    })
    client.on('entity_metadata', p => {
      const door = doors.get(p.entityId)
      const stack = p.metadata.find(field => field.key === 23)?.value
      if (door && stack) door.model = stack.components?.find(c => c.type === 'custom_model_data')?.data
    })
    for (const name of ['rel_entity_move', 'entity_move_look', 'entity_teleport']) {
      client.on(name, p => {
        const door = doors.get(p.entityId)
        if (!door) return
        door.z = p.z ?? door.z + p.dZ / 4096
        door.min = Math.min(door.min, door.z)
        door.max = Math.max(door.max, door.z)
      })
    }
    client.on('end', reason => {
      clearTimeout(done)
      clearTimeout(timeout)
      if (reason !== 'observed') reject(new Error(username + ' disconnected: ' + reason))
      resolve({ username, world, ids, visible, positions, doors })
    })
  })
}

async function test () {
  const pair = await Promise.all([board('DeckTestA'), board('DeckTestB')])
  assert.notEqual(pair[0].world, pair[1].world)
  assert.ok([...pair[0].ids].every(id => !pair[1].ids.has(id)))
  for (const { username, world, ids, visible, positions, doors } of pair) {
    assert.match(world, /^minecraft:hd2deck_r31_[0-9]+$/)
    assert.equal(ids.size, 558)
    assert.equal([...visible.values()].filter(type => type === 'item_display').length, 505)
    assert.equal([...visible.values()].filter(type => type === 'block_display').length, 53)
    assert.equal(positions[0].x, 66.53)
    assert.equal(positions.at(-1).x, 62.38)
    assert.ok(positions.length >= 35)
    assert.ok(positions.every((p, i) => p.y === 71 && p.z === 100.5 && p.yaw === 90 &&
      (!i || (p.x <= positions[i-1].x && positions[i-1].x - p.x < .19))))
    const left = [...doors.values()].find(d => d.model === 32189)
    const right = [...doors.values()].find(d => d.model === 32190)
    assert.ok(Math.abs(left.min - 99.8) < .001 && Math.abs(right.max - 101.2) < .001)
    assert.ok(Math.abs(left.z - 100.5) < .001 && Math.abs(right.z - 100.5) < .001)
    console.log(JSON.stringify({ username, world, displays: visible.size, positions: positions.length, left, right }))
  }
  console.log('PASS: two distinct private decks, 0 shared UUIDs, both doors and walks complete')
}
test().catch(error => { console.error(error); process.exitCode = 1 })
