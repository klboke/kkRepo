// CSS @import expansion and validation shared by the UI build.

const TOKENS = /\/\*[\s\S]*?\*\/|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'/g;
const IMPORT = /\/\*[\s\S]*?\*\/|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|@import\s+(?:url\(\s*(?:"([^"]*)"|'([^']*)'|([^)\s]+))\s*\)|"([^"]*)"|'([^']*)')\s*;\n?/g;

export function normalizeLineEndings(text) {
  return text.replace(/\r\n/g, "\n");
}

export function expandCssImports(source, load) {
  return source.replace(IMPORT, (token, urlDouble, urlSingle, urlBare, stringDouble, stringSingle) => {
    if (!token.startsWith("@import")) return token;
    const specifier = urlDouble ?? urlSingle ?? urlBare ?? stringDouble ?? stringSingle;
    const replacement = load(specifier);
    return replacement == null ? token : replacement;
  });
}

export function assertNoUnresolvedImports(css, app) {
  const neutralized = css.replace(TOKENS, token => (token.startsWith("/*") ? "" : '""'));
  if (/@import\b/i.test(neutralized)) {
    throw new Error(`Unresolved CSS @import in ${app} styles`);
  }
}
