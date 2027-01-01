// CSS @import expansion and validation shared by the UI build.

const IMPORT = /\/\*[\s\S]*?\*\/|"(?:\\[\s\S]|[^"\\])*"|'(?:\\[\s\S]|[^'\\])*'|@import(?:\s|\/\*[\s\S]*?\*\/)*(?:url\(\s*(?:"([^"]*)"|'([^']*)'|([^)\s]+))\s*\)|"([^"]*)"|'([^']*)')(?:\s|\/\*[\s\S]*?\*\/)*;\n?/gi;
const CHECK = /\/\*[\s\S]*?\*\/|"(?:\\[\s\S]|[^"\\])*"|'(?:\\[\s\S]|[^'\\])*'|url\([^)]*\)/gi;

export function normalizeLineEndings(text) {
  return text.replace(/\r\n/g, "\n");
}

export function expandCssImports(source, load) {
  return source.replace(IMPORT, (token, urlDouble, urlSingle, urlBare, stringDouble, stringSingle) => {
    if (!token.toLowerCase().startsWith("@import")) return token;
    const specifier = urlDouble ?? urlSingle ?? urlBare ?? stringDouble ?? stringSingle;
    const replacement = load(specifier);
    return replacement == null ? token : replacement;
  });
}

export function assertNoUnresolvedImports(css, app) {
  const neutralized = css.replace(CHECK, token => {
    if (token.startsWith("/*")) return " ";
    if (/^url\(/i.test(token)) return "url()";
    return '""';
  });
  if (/@import\b/i.test(neutralized)) {
    throw new Error(`Unresolved CSS @import in ${app} styles`);
  }
}
