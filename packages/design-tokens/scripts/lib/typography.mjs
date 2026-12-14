import { aliasTarget } from './tokens.mjs';

const FIELD_GROUPS = {
  fontFamily: [/^font\.family\.(sans|mono)$/, 'fontFamily'],
  fontSize: [/^font\.size\.[^.]+$/, 'dimension'],
  fontWeight: [/^font\.weight\.[^.]+$/, 'fontWeight'],
  lineHeight: [/^font\.(lineHeight|leading)\.[^.]+$/, 'number'],
  letterSpacing: [/^font\.tracking\.[^.]+$/, 'dimension'],
};
const DYNAMIC_TYPE = new Set([
  'largeTitle', 'title', 'title2', 'title3', 'headline', 'subheadline',
  'body', 'callout', 'footnote', 'caption', 'caption2',
]);

export const isTypographyToken = token => token.type === 'typography' || token.path.startsWith('font.style.');

export function typographyProblems({ path, type, value }, index) {
  if (type !== 'typography' || !/^font\.style\.[^.]+$/.test(path)) {
    return ['expected a typography composite under font.style'];
  }
  if (!value || typeof value !== 'object' || Array.isArray(value)) {
    return ['expected a typography object'];
  }
  const problems = [];
  for (const [field, [group, expectedType]] of Object.entries(FIELD_GROUPS)) {
    const target = aliasTarget(value[field]);
    if (target === null || !group.test(target) || index.get(target)?.type !== expectedType) {
      problems.push(`${field}: expected a reference to an existing ${field} token`);
    }
  }
  if (!DYNAMIC_TYPE.has(value.relativeTo)) problems.push('relativeTo: expected a SwiftUI Dynamic Type style');
  for (const field of Object.keys(value)) {
    if (!Object.hasOwn(FIELD_GROUPS, field) && field !== 'relativeTo') problems.push(`unexpected field ${field}`);
  }
  return problems;
}
