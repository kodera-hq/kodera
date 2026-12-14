import { aliasTarget } from './tokens.mjs';
import { THEMES } from './themes.mjs';
import { ELEVATION_LEVELS, elevationLayers } from './elevation.mjs';
import { isTypographyToken, typographyProblems } from './typography.mjs';

const upper = name => name[0].toUpperCase() + name.slice(1);
const apiPrefix = 'KoderaTokens.';
const MAX_INT = 2 ** 31 - 1;
const composeFloat = value => Number.isFinite(Math.fround(value));

function em(value, path, fail) {
  const match = typeof value === 'string' && /^-?(?:0|[1-9]\d*)(?:\.\d+)?em$/.test(value);
  const magnitude = match ? Number(value.slice(0, -2)) : NaN;
  if (!composeFloat(magnitude)) fail(`em tracking ${path}`);
  return magnitude;
}

function positiveInt(value, path, fail) {
  if (!Number.isInteger(value) || value <= 0 || value > MAX_INT) fail(path);
  return value;
}

function milliseconds(value, path, fail) {
  const match = typeof value === 'string' && /^(?:0|[1-9]\d*)ms$/.test(value);
  return positiveInt(match ? Number(value.slice(0, -2)) : NaN, `duration ${path}: expected positive whole milliseconds`, fail);
}

export function collectMobile({ index, take, used, identifier, dimension, color, fail }) {
  // Register each emitted leaf with the existing manifest and collision check.
  // The groups also give both renderers the same ordering and member names.
  const groups = new Map();
  const collect = (path, group, name, type) => {
    const entry = take(path, `${apiPrefix}${group}.${name}`, type);
    if (!groups.has(group)) groups.set(group, []);
    groups.get(group).push(entry);
    return entry;
  };

  const mobileTypes = { 'message.group-window': 'duration', 'composer.max-lines': 'number' };
  const hairline = 'component.mobile.border.hairline';
  for (const token of index.values()) {
    const { path, segments } = token;
    if (path.startsWith('component.mobile.')) {
      if (segments.length !== 4) fail(`mobile path ${path}`);
      const [, , category, member] = segments;
      const type = mobileTypes[`${category}.${member}`] ?? 'dimension';
      const entry = collect(path, `Mobile.${upper(identifier(category))}`, identifier(member), type);
      const native = token.node.$extensions?.kodera?.native;
      if (native !== (path === hairline ? 'hairline' : undefined)) fail(`mobile native mapping ${path}`);
      if (native === 'hairline') {
        entry.value = dimension(entry.value, path);
        entry.units = { source: 'px', swift: 'physical pixel via displayScale', compose: 'Dp.Hairline' };
      } else if (type === 'dimension') {
        entry.value = dimension(entry.value, path);
        entry.units = { source: 'px', swift: 'pt', compose: 'dp' };
      } else if (type === 'duration') {
        entry.value = milliseconds(entry.value, path, fail);
        entry.units = { source: 'ms', swift: 's', compose: 'ms' };
      } else {
        entry.value = positiveInt(entry.value, `mobile positive integer ${path}`, fail);
      }
    } else if (/^font\.(lineHeight|leading)\.[^.]+$/.test(path)) {
      const entry = collect(path, 'LineHeight', identifier(segments[2]), 'number');
      if (typeof entry.value !== 'number' || entry.value <= 0 || !composeFloat(entry.value)) fail(`line height ratio ${path}`);
      entry.units = { source: 'ratio', swift: 'ratio', compose: 'em' };
    } else if (path.startsWith('font.tracking.')) {
      const entry = collect(path, 'Tracking', identifier(segments[2]), 'dimension');
      entry.value = em(entry.value, path, fail);
      entry.units = { source: 'em', swift: 'em', compose: 'em' };
    } else if (path.startsWith('motion.duration.')) {
      const entry = collect(path, 'Duration', identifier(segments[2]), 'duration');
      entry.value = milliseconds(entry.value, path, fail);
      entry.units = { source: 'ms', swift: 's', compose: 'ms' };
    } else if (path.startsWith('motion.easing.')) {
      const entry = collect(path, 'Easing', identifier(segments[2]), 'cubicBezier');
      const points = entry.value;
      if (!Array.isArray(points) || points.length !== 4 || !points.every(v => typeof v === 'number' && composeFloat(v))
        || points[0] < 0 || points[0] > 1 || points[2] < 0 || points[2] > 1) fail(`cubic Bézier ${path}`);
    } else if (isTypographyToken(token)) {
      const problems = typographyProblems(token, index);
      if (problems.length) fail(`typography ${path}: ${problems.join(', ')}`);
      collect(path, 'TextStyle', identifier(segments[2]), 'typography');
    }
  }

  if ([...index.keys()].some(path => path.startsWith('semantic.elevation.'))) {
    for (const theme of THEMES) {
      for (const level of ELEVATION_LEVELS) {
        const path = `semantic.elevation.${theme}.${level}`;
        const entry = collect(path, `ElevationSet.${identifier(theme)}`, identifier(level), 'shadow');
        entry.value = elevationLayers(entry.value, path, index, color, fail);
        entry.colorSpace = 'sRGB';
        entry.units = { source: 'px', swift: 'pt', compose: 'dp' };
        for (const alias of entry.aliases) used.add(alias);
      }
    }
  }
  return groups;
}

export function emitMobile(groups, { entries, number, swColor, ktColor }) {
  const swift = [];
  const kotlin = [];
  const imports = new Set();
  const ktFloat = value => `${number(value)}f`;
  const nameOf = entry => entry.api.split('.').at(-1);
  const apiByPath = new Map(entries.map(entry => [entry.path, entry.api.slice(apiPrefix.length)]));
  const emit = (indent, name, sw, kt) => {
    swift.push(`${indent}public static let ${name}${sw}`);
    kotlin.push(`${indent}public val ${name} = ${kt}`);
  };

  if (groups.has('Tracking')) {
    swift.push(
      '    public struct LetterSpacing: Sendable {',
      '        public let em: CGFloat',
      '        public func points(for fontSize: CGFloat) -> CGFloat { em * fontSize }',
      '    }',
    );
    imports.add('androidx.compose.ui.unit.em');
  }
  if (groups.has('Easing')) {
    swift.push(
      '    public struct CubicBezier: Sendable {',
      '        public let x1: Double',
      '        public let y1: Double',
      '        public let x2: Double',
      '        public let y2: Double',
      '    }',
    );
    imports.add('androidx.compose.animation.core.CubicBezierEasing');
  }
  if (groups.has('TextStyle')) {
    swift.push(
      '    public struct Typography: Sendable {',
      '        public let family: Family',
      '        public let size: CGFloat',
      '        public let weight: Font.Weight',
      '        public let lineHeight: CGFloat',
      '        public let tracking: LetterSpacing',
      '        public let relativeTo: Font.TextStyle',
      '    }',
    );
    imports.add('androidx.compose.ui.text.TextStyle as ComposeTextStyle');
    imports.add('androidx.compose.ui.text.font.FontFamily as ComposeFontFamily');
    imports.add('androidx.compose.ui.text.style.LineHeightStyle');
  }
  if ([...groups.keys()].some(group => group.startsWith('ElevationSet.'))) {
    swift.push(
      '    public struct ShadowLayer: Sendable {',
      '        public let color: Color',
      '        public let offsetX: CGFloat',
      '        public let offsetY: CGFloat',
      '        public let blur: CGFloat',
      '        public let spread: CGFloat',
      '    }',
    );
    kotlin.push('    public data class ShadowLayer(public val color: Color, public val offsetX: Dp, public val offsetY: Dp, public val blur: Dp, public val spread: Dp)');
    imports.add('androidx.compose.ui.unit.Dp');
  }

  let namespace;
  for (const [group, members] of groups) {
    const [parent, child] = group.split('.');
    const next = child ? parent : undefined;
    if (namespace !== next) {
      if (namespace) { swift.push('    }'); kotlin.push('    }'); }
      if (next) { swift.push(`    public enum ${next} {`); kotlin.push(`    public object ${next} {`); }
      namespace = next;
    }
    const groupIndent = child ? '        ' : '    ';
    const indent = `${groupIndent}    `;
    swift.push(`${groupIndent}public enum ${child ?? parent} {`);
    kotlin.push(`${groupIndent}public object ${child ?? parent} {`);

    for (const entry of members) {
      const name = nameOf(entry);
      const { value, type } = entry;
      if (group === 'Tracking') {
        emit(indent, name, ` = LetterSpacing(em: ${number(value)})`, `(${ktFloat(value)}).em`);
      } else if (group === 'LineHeight') {
        emit(indent, name, `: CGFloat = ${number(value)}`, `${ktFloat(value)}.em`);
      } else if (type === 'duration') {
        emit(indent, name, `: TimeInterval = ${number(value / 1000)}`, String(value));
      } else if (type === 'cubicBezier') {
        const [x1, y1, x2, y2] = value.map(number);
        emit(indent, name, ` = CubicBezier(x1: ${x1}, y1: ${y1}, x2: ${x2}, y2: ${y2})`,
          `CubicBezierEasing(${value.map(ktFloat).join(', ')})`);
      } else if (type === 'typography') {
        const { fontSize, fontWeight, fontFamily, lineHeight, letterSpacing, relativeTo } = value;
        const ref = field => apiByPath.get(aliasTarget(field));
        const family = aliasTarget(fontFamily) === 'font.family.mono' ? 'Monospace' : 'SansSerif';
        emit(indent, name,
          ` = Typography(family: ${ref(fontFamily)}, size: ${ref(fontSize)}, weight: ${ref(fontWeight)}, lineHeight: ${ref(lineHeight)}, tracking: ${ref(letterSpacing)}, relativeTo: .${relativeTo})`,
          `ComposeTextStyle(fontFamily = ComposeFontFamily.${family}, fontSize = ${ref(fontSize)}, fontWeight = ${ref(fontWeight)}, lineHeight = ${ref(lineHeight)}, letterSpacing = ${ref(letterSpacing)}, lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None))`);
      } else if (type === 'shadow') {
        const swLayers = value.map(layer => `ShadowLayer(color: ${swColor(layer.color)}, offsetX: ${number(layer.offsetX)}, offsetY: ${number(layer.offsetY)}, blur: ${number(layer.blur)}, spread: ${number(layer.spread)})`);
        const ktLayers = value.map(layer => `ShadowLayer(color = ${ktColor(layer.color)}, offsetX = ${layer.offsetX}.dp, offsetY = ${layer.offsetY}.dp, blur = ${layer.blur}.dp, spread = ${layer.spread}.dp)`);
        emit(indent, name, ` = [${swLayers.join(', ')}]`, `listOf(${ktLayers.join(', ')})`);
      } else if (entry.units?.compose === 'Dp.Hairline') {
        swift.push(`${indent}public static func ${name}(displayScale: CGFloat) -> CGFloat { 1 / displayScale }`);
        kotlin.push(`${indent}public val ${name} = Dp.Hairline`);
        imports.add('androidx.compose.ui.unit.Dp');
      } else if (type === 'dimension') {
        emit(indent, name, `: CGFloat = ${number(value)}`, `${value}.dp`);
      } else {
        emit(indent, name, `: Int = ${value}`, String(value));
      }
    }
    if (group === 'Mobile.HitTarget') {
      emit(indent, 'minimum', ' = ios', 'android');
    }
    swift.push(`${groupIndent}}`);
    kotlin.push(`${groupIndent}}`);
  }
  if (namespace) { swift.push('    }'); kotlin.push('    }'); }
  return { swift, kotlin, imports };
}

export const MOBILE_MAPPING = {
  lineHeights: 'Ratios of resolved font size; Compose uses em',
  tracking: 'em; Swift points(for:) multiplies by the resolved font size',
  durations: 'Source milliseconds; Swift TimeInterval in seconds and Compose Int in milliseconds',
  easings: 'Cubic Bézier control points; Swift data and Compose CubicBezierEasing',
  elevation: 'Ordered sRGB shadow layers; lengths map to points/dp. Compose can apply signed spread; SwiftUI View.shadow omits spread',
  hairline: 'CSS fallback in px; Swift one physical pixel via displayScale and Compose Dp.Hairline',
  hitTarget: 'Mobile.HitTarget.minimum selects the iOS point or Android dp token at generation time',
  typography: 'Token references plus Swift Dynamic Type and Compose em line height/spacing; consumers may bind their bundled font',
};
