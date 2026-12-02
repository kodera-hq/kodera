import test from 'node:test'
import assert from 'node:assert/strict'
import * as Y from 'yjs'
import { inspect, load, replace, Refused, MAX_STATE } from '../engine.mjs'

function checkRoundTrip(doc) {
  const restored = load(Y.encodeStateAsUpdate(doc))
  try { return inspect(restored) } finally { restored.destroy() }
}

test('anchored comments survive inspection, replay and later content replacement', () => {
  const doc = new Y.Doc()
  try {
    const comments = doc.getArray('anchoredComments')
    const map = new Y.Map()
    map.set('id', 'comment-map');map.set('resolved', false)
    comments.push([{id: 'comment-json', anchor: {from: 1, to: 4}, replies: [{text: 'Hello'}]}, map])
    assert.equal(inspect(doc).markdown, '')
    assert.equal(checkRoundTrip(doc).markdown, '')
    assert.equal(replace(doc, 'Document text').markdown.trim(), 'Document text')
    assert.equal(comments.length, 2)
    assert.equal(checkRoundTrip(doc).markdown.trim(), 'Document text')
  } finally { doc.destroy() }
})

test('empty comment arrays and decoded uninstantiated roots are admitted', () => {
  const doc = new Y.Doc()
  try {
    const comments = doc.getArray('anchoredComments')
    comments.push([{id: 'deleted'}]);comments.delete(0, 1)
    assert.equal(inspect(doc).markdown, '')
    assert.equal(checkRoundTrip(doc).markdown, '')
  } finally { doc.destroy() }
})

for (const [label, populate] of [
  ['wrong shared type', doc => doc.getMap('anchoredComments').set('id', 'bad')],
  ['wrong empty shared type', doc => doc.getText('anchoredComments')],
  ['too many comments', doc => doc.getArray('anchoredComments').push(Array.from({length: 501}, () => ({id: 'c'})))],
  ['primitive entry', doc => doc.getArray('anchoredComments').push(['bad'])],
  ['prototype key', doc => doc.getArray('anchoredComments').push([JSON.parse('{"nested":{"__proto__":{}}}')])],
  ['constructor key', doc => doc.getArray('anchoredComments').push([{nested: {constructor: 'bad'}}])],
  ['prototype map key', doc => { const m = new Y.Map();m.set('prototype', 'bad');doc.getArray('anchoredComments').push([m]) }],
  ['control text', doc => doc.getArray('anchoredComments').push([{text: 'bad\u0001'}])],
  ['control key', doc => doc.getArray('anchoredComments').push([{'bad\u0000': true}])],
  ['non JSON number', doc => doc.getArray('anchoredComments').push([{value: Infinity}])],
  ['serialized size', doc => doc.getArray('anchoredComments').push([{text: 'x'.repeat(MAX_STATE)}])],
]) {
  test(`anchored comments refuse ${label}`, () => {
    const doc = new Y.Doc()
    try { populate(doc);assert.throws(() => inspect(doc), Refused) } finally { doc.destroy() }
  })
}

test('a decoded map cannot masquerade as an anchored comments array', () => {
  const doc = new Y.Doc()
  try {
    doc.getMap('anchoredComments').set('id', 'bad')
    assert.throws(() => checkRoundTrip(doc), Refused)
  } finally { doc.destroy() }
})
