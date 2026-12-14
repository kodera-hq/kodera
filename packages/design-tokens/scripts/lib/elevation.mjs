import { aliasTarget, resolveValue } from './tokens.mjs';

export const ELEVATION_LEVELS = ['raised', 'overlay', 'drawer', 'dialog'];

export function elevationLayers(value, path, index, color, fail) {
  const layers = Array.isArray(value) ? value : [value];
  if (!layers.length) fail(`elevation ${path}: expected at least one layer`);
  return layers.map((layer, i) => {
    const location = `${path}[${i}]`;
    const lengths = ['offsetX', 'offsetY', 'blur', 'spread'];
    if (!layer || typeof layer !== 'object' || Object.keys(layer).length !== lengths.length + 1) {
      fail(`elevation ${location}: expected color and four lengths`);
    }
    const result = {};
    for (const field of lengths) {
      const raw = layer[field];
      const length = typeof raw === 'string' && /^-?(?:0|[1-9]\d*)(?:\.\d+)?px$/.test(raw)
        ? Number(raw.slice(0, -2))
        : NaN;
      if (!Number.isFinite(Math.fround(length)) || (field === 'blur' && length < 0)) {
        fail(`elevation ${location}.${field}: expected a representable px length`);
      }
      result[field] = length;
    }
    const target = aliasTarget(layer.color);
    if (target !== null && index.get(target)?.type !== 'color') {
      fail(`elevation ${location}.color: expected a color reference`);
    }
    return { color: color(resolveValue(layer.color, index), location), ...result };
  });
}
