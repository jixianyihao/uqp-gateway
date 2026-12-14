export type TokenKind = 'ident' | 'quotedIdent' | 'number' | 'string' | 'punct' | 'param' | 'eof';

export interface Token {
  kind: TokenKind;
  /** Raw source text of the token. */
  text: string;
  /** Decoded value for strings, quoted identifiers, numbers and parameters. */
  value?: string | number;
  /** Absolute offset inside the original SQL text. */
  start: number;
  end: number;
}

export interface StatementSlice {
  /** Trimmed statement text without the trailing semicolon. */
  text: string;
  /** Absolute offset of the first character of the statement. */
  start: number;
  /** Absolute offset just after the last character of the statement. */
  end: number;
}

const IDENT_START = /[A-Za-z_]/;
const IDENT_PART = /[A-Za-z0-9_]/;
const DIGIT = /[0-9]/;

/**
 * Splits a SQL script into statements. Quotes, backticks and comments are
 * respected so a `;` inside them does not split the script.
 */
export function splitStatementSlices(sql: string): StatementSlice[] {
  const slices: StatementSlice[] = [];
  const length = sql.length;
  let index = 0;
  let segmentStart = 0;

  const pushSegment = (end: number): void => {
    const raw = sql.slice(segmentStart, end);
    const trimmed = raw.trim();
    if (!trimmed) return;
    const leading = raw.length - raw.trimStart().length;
    slices.push({
      text: trimmed,
      start: segmentStart + leading,
      end: segmentStart + leading + trimmed.length,
    });
  };

  while (index < length) {
    const char = sql[index];
    if (char === '-' && sql[index + 1] === '-') {
      while (index < length && sql[index] !== '\n') index += 1;
      continue;
    }
    if (char === '/' && sql[index + 1] === '*') {
      index += 2;
      while (index < length && !(sql[index] === '*' && sql[index + 1] === '/')) index += 1;
      index = Math.min(length, index + 2);
      continue;
    }
    if (char === "'" || char === '"') {
      const quote = char;
      index += 1;
      while (index < length) {
        if (sql[index] === quote) {
          if (sql[index + 1] === quote) {
            index += 2;
            continue;
          }
          index += 1;
          break;
        }
        index += 1;
      }
      continue;
    }
    if (char === '`') {
      index += 1;
      while (index < length && sql[index] !== '`') index += 1;
      index = Math.min(length, index + 1);
      continue;
    }
    if (char === ';') {
      pushSegment(index);
      segmentStart = index + 1;
      index += 1;
      continue;
    }
    index += 1;
  }
  pushSegment(length);

  return slices;
}

/** Statement texts of a script, trimmed and without trailing semicolons. */
export function splitStatements(sql: string): string[] {
  return splitStatementSlices(sql).map((slice) => slice.text);
}

/** Turns a chunk of SQL into tokens. Offsets are shifted by `baseOffset`. */
export function tokenize(src: string, baseOffset = 0): Token[] {
  const tokens: Token[] = [];
  const length = src.length;
  let index = 0;

  while (index < length) {
    const char = src[index];

    if (/\s/.test(char)) {
      index += 1;
      continue;
    }
    if (char === '-' && src[index + 1] === '-') {
      while (index < length && src[index] !== '\n') index += 1;
      continue;
    }
    if (char === '/' && src[index + 1] === '*') {
      index += 2;
      while (index < length && !(src[index] === '*' && src[index + 1] === '/')) index += 1;
      index = Math.min(length, index + 2);
      continue;
    }
    if (char === "'" || char === '"') {
      const quote = char;
      const start = index;
      index += 1;
      let value = '';
      while (index < length) {
        if (src[index] === quote) {
          if (src[index + 1] === quote) {
            value += quote;
            index += 2;
            continue;
          }
          index += 1;
          break;
        }
        value += src[index];
        index += 1;
      }
      tokens.push({
        kind: 'string',
        text: src.slice(start, index),
        value,
        start: baseOffset + start,
        end: baseOffset + index,
      });
      continue;
    }
    if (char === '`') {
      const start = index;
      index += 1;
      let value = '';
      while (index < length && src[index] !== '`') {
        value += src[index];
        index += 1;
      }
      if (index < length) index += 1;
      tokens.push({
        kind: 'quotedIdent',
        text: src.slice(start, index),
        value,
        start: baseOffset + start,
        end: baseOffset + index,
      });
      continue;
    }
    if (char === '{' && src[index + 1] === '{') {
      const start = index;
      index += 2;
      let name = '';
      while (index < length && src[index] !== '}') {
        name += src[index];
        index += 1;
      }
      index = Math.min(length, index + 2);
      tokens.push({
        kind: 'param',
        text: src.slice(start, index),
        value: name.trim(),
        start: baseOffset + start,
        end: baseOffset + index,
      });
      continue;
    }
    if (char === ':' && IDENT_START.test(src[index + 1] ?? '')) {
      const start = index;
      index += 1;
      let name = '';
      while (index < length && IDENT_PART.test(src[index])) {
        name += src[index];
        index += 1;
      }
      tokens.push({
        kind: 'param',
        text: src.slice(start, index),
        value: name,
        start: baseOffset + start,
        end: baseOffset + index,
      });
      continue;
    }
    if (DIGIT.test(char) || (char === '.' && DIGIT.test(src[index + 1] ?? ''))) {
      const start = index;
      while (index < length && DIGIT.test(src[index])) index += 1;
      if (src[index] === '.' && DIGIT.test(src[index + 1] ?? '')) {
        index += 1;
        while (index < length && DIGIT.test(src[index])) index += 1;
      }
      if (src[index] === 'e' || src[index] === 'E') {
        const saved = index;
        index += 1;
        if (src[index] === '+' || src[index] === '-') index += 1;
        if (DIGIT.test(src[index] ?? '')) {
          while (index < length && DIGIT.test(src[index])) index += 1;
        } else {
          index = saved;
        }
      }
      const text = src.slice(start, index);
      tokens.push({
        kind: 'number',
        text,
        value: Number(text),
        start: baseOffset + start,
        end: baseOffset + index,
      });
      continue;
    }
    if (IDENT_START.test(char)) {
      const start = index;
      while (index < length && IDENT_PART.test(src[index])) index += 1;
      tokens.push({
        kind: 'ident',
        text: src.slice(start, index),
        start: baseOffset + start,
        end: baseOffset + index,
      });
      continue;
    }

    const pair = src.slice(index, index + 2);
    if (pair === '<=' || pair === '>=' || pair === '!=' || pair === '<>' || pair === '||') {
      tokens.push({ kind: 'punct', text: pair, start: baseOffset + index, end: baseOffset + index + 2 });
      index += 2;
      continue;
    }

    tokens.push({ kind: 'punct', text: char, start: baseOffset + index, end: baseOffset + index + 1 });
    index += 1;
  }

  tokens.push({ kind: 'eof', text: '', start: baseOffset + length, end: baseOffset + length });
  return tokens;
}
