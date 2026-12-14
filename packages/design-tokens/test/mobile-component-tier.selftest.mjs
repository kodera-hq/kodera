import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { ROOT, indexTokens, resolve } from '../scripts/lib/tokens.mjs';
import { THEMES } from '../scripts/lib/themes.mjs';
import preset from '../dist/tailwind.preset.js';

const read = path => readFileSync(`${ROOT}/${path}`, 'utf8');
const index = indexTokens(JSON.parse(read('tokens.json')));
const { entries, excluded, mapping } = JSON.parse(read('dist/native/manifest.json'));
const swift = read('dist/native/KoderaTokens.swift');
const kotlin = read('dist/native/KoderaTokens.kt');
const byPath = new Map(entries.map(entry => [entry.path, entry]));

test('all 32 mobile component paths resolve through typed aliases and ship on all platforms', () => {
  const tokens = [...index.values()].filter(token => token.path.startsWith('component.mobile.'));
  const css = read('dist/tokens.css');
  assert.equal(tokens.length, 32);
  for (const { path, type } of tokens) {
    const entry = byPath.get(path);
    assert.ok(entry, path);
    assert.equal(entry.type, type, path);
    assert.equal(entry.aliases[0], path);
    assert.ok(entry.aliases[1]?.startsWith('semantic.mobile.'), path);
    assert.ok(entry.aliases[2]?.startsWith('space.mobile.') || entry.aliases[2]?.startsWith('motion.interval.'), path);
    assert.equal(entry.value, Number.parseFloat(resolve(path, index)), path);
    assert.ok(css.includes(`--${path.replaceAll('.', '-')}: ${resolve(path, index)};`), path);
  }
  assert.ok(!Object.keys(preset.theme.extend.spacing).some(key => /mobile/.test(key)));
  assert.equal(preset.theme.extend.fontSize['md-plus'], '15px');
  assert.match(swift, /minimum = ios/);
  assert.match(kotlin, /minimum = android/);
  assert.match(swift, /hairline\(displayScale: CGFloat\) -> CGFloat \{ 1 \/ displayScale \}/);
  assert.match(kotlin, /hairline = Dp\.Hairline/);
  assert.match(swift, /groupWindow: TimeInterval = 300\.0/);
  assert.match(kotlin, /groupWindow = 300000/);
});

test('native typography emits the approved metrics and Dynamic Type roles', () => {
  const roles = [
    ['large-title', 30, 34, 600, -0.045, 'largeTitle'],
    ['title', 20, 25, 600, -0.02, 'title2'],
    ['headline', 16, 21, 600, 0, 'headline'],
    ['body', 16, 24, 400, 0, 'body'],
    ['body-compact', 15, 20, 400, 0, 'body'],
    ['author', 15, 20, 600, 0, 'body'],
    ['callout', 14, 19, 500, 0, 'callout'],
    ['footnote', 13, 18, 400, 0, 'footnote'],
    ['caption', 12, 16, 500, 0, 'caption'],
    ['section-label', 12, 16, 600, 0.04, 'caption'],
    ['mono', 13, 18, 400, 0, 'footnote'],
    ['mono-caption', 12, 16, 400, 0, 'caption2'],
  ];
  for (const [role, size, height, weight, tracking, relativeTo] of roles) {
    const entry = byPath.get(`font.style.${role}`);
    const value = entry.value;
    const metric = key => byPath.get(value[key].slice(1, -1)).value;
    assert.equal(metric('fontSize'), size, role);
    assert.equal(metric('lineHeight'), height / size, role);
    assert.equal(metric('fontWeight'), weight, role);
    assert.equal(metric('letterSpacing'), tracking, role);
    assert.equal(value.fontFamily, role.startsWith('mono') ? '{font.family.mono}' : '{font.family.sans}');
    assert.equal(value.relativeTo, relativeTo, role);
    const member = entry.api.split('.').at(-1);
    assert.match(swift, new RegExp(`static let ${member} = Typography\\(.*relativeTo: \\.${relativeTo}\\)`));
    assert.match(kotlin, new RegExp(`val ${member} = ComposeTextStyle\\(.*lineHeight = LineHeight\\..*letterSpacing = Tracking\\..*LineHeightStyle`));
  }
  assert.match(swift, /points\(for fontSize: CGFloat\) -> CGFloat \{ em \* fontSize \}/);
});

test('native motion and elevation carry the source values and signed spread', () => {
  for (const token of index.values()) {
    if (token.path.startsWith('motion.duration.')) {
      assert.equal(byPath.get(token.path).value, Number.parseInt(resolve(token.path, index), 10));
    }
    if (token.path.startsWith('motion.easing.')) {
      assert.deepEqual(byPath.get(token.path).value, resolve(token.path, index));
    }
  }
  for (const theme of THEMES) {
    for (const level of ['raised', 'overlay', 'drawer', 'dialog']) {
      const path = `semantic.elevation.${theme}.${level}`;
      const entry = byPath.get(path);
      assert.equal(entry.value.length, 1, path);
      assert.equal(entry.value[0].spread, Number.parseFloat(resolve(path, index).spread), path);
      assert.equal(entry.colorSpace, 'sRGB', path);
      assert.ok(entry.aliases.every(alias => !excluded.some(item => item.path === alias)), path);
    }
  }
  assert.match(swift, /raised = \[ShadowLayer\(.*spread: -16\.0\)/);
  assert.match(kotlin, /raised = listOf\(ShadowLayer\(.*spread = -16\.dp\)/);
  for (const key of ['lineHeights', 'tracking', 'durations', 'easings', 'elevation', 'hairline', 'hitTarget', 'typography']) {
    assert.ok(mapping[key], key);
  }
});
