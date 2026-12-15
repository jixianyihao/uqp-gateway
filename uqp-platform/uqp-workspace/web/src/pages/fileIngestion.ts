const MAX_ROWS = 5_000;
const MAX_COLUMNS = 100;
const tooManyRows = '小文件最多支持 5,000 行，请拆分文件或使用批量入湖管道。';

interface ParsedFile {
  columns: { name: string; inferredType: 'BIGINT' | 'DOUBLE' | 'VARCHAR' }[];
  rows: string[][];
  error?: string;
}

function jsonRecords(text: string): string[][] {
  const input: unknown = JSON.parse(text);
  if (!Array.isArray(input) || !input.length) throw new Error('JSON 文件须为非空对象数组。');
  if (input.length > MAX_ROWS) throw new Error(tooManyRows);
  const keys = Object.keys(input[0] ?? {});
  if (!keys.length || keys.length > MAX_COLUMNS) throw new Error('文件需要 1 到 100 列。');
  const rows = input.map((row: unknown, i) => {
    if (!row || typeof row !== 'object' || Array.isArray(row) || Object.keys(row).length !== keys.length
        || keys.some((key) => !Object.hasOwn(row, key))) {
      throw new Error(`JSON 第 ${i + 1} 行必须是与首行字段一致的对象。`);
    }
    return keys.map((key) => {
      const cell = (row as Record<string, unknown>)[key];
      if (cell === null) return '';
      if (typeof cell === 'object') throw new Error(`JSON 第 ${i + 1} 行的 ${key} 不支持嵌套对象或数组。`);
      if (typeof cell === 'number' && (!Number.isFinite(cell) || (Number.isInteger(cell) && !Number.isSafeInteger(cell)))) {
        throw new Error(`JSON 第 ${i + 1} 行的 ${key} 超出安全数值范围，请改用字符串。`);
      }
      return String(cell);
    });
  });
  return [keys, ...rows];
}

// Count complete records, including quoted fields that span several physical lines.
function delimitedRecords(text: string, separator: string): string[][] {
  const records: string[][] = [];
  let record: string[] = [];
  let value = '';
  let quoted = false;
  let closed = false;
  for (let i = 0; i <= text.length; i++) {
    const ch = text[i] ?? '\n';
    if (quoted) {
      if (ch !== '"') value += ch;
      else if (text[i + 1] === '"') {
        value += '"';
        i++;
      } else {
        quoted = false;
        closed = true;
      }
    } else if (ch === separator || ch === '\r' || ch === '\n') {
      if (ch !== separator && !record.length && !value && !closed) continue;
      record.push(value);
      if (record.length > MAX_COLUMNS) throw new Error('小文件最多支持 100 列。');
      value = '';
      closed = false;
      if (ch !== separator) {
        if (records.length > MAX_ROWS) throw new Error(tooManyRows);
        records.push(record);
        record = [];
      }
    } else if (ch === '"' && !value && !closed) {
      quoted = true;
    } else if (closed || ch === '"') {
      throw new Error(`第 ${records.length + 1} 条记录的引号格式有误。`);
    } else {
      value += ch;
    }
  }
  if (quoted) throw new Error('文件中有未闭合的双引号。');
  return records;
}

function inferType(values: string[]): ParsedFile['columns'][number]['inferredType'] {
  if (!values.length || !values.every((s) => /^-?(?:0|[1-9]\d*)(?:\.\d+)?$/.test(s) && Number.isFinite(Number(s)))) {
    return 'VARCHAR';
  }
  if (values.some((s) => s.includes('.'))) return 'DOUBLE';
  return values.every((s) => s.length <= 20 && BigInt.asIntN(64, BigInt(s)) === BigInt(s)) ? 'BIGINT' : 'VARCHAR';
}

/** A rejected import has no usable rows. The preview and approval share the same validated data. */
export function parseIngestionFile(raw: string, filename = ''): ParsedFile {
  const text = raw.replace(/^\uFEFF/, '');
  try {
    if (text.includes('\0')) throw new Error('文件包含无效字符，请使用 UTF-8 文本。');
    const json = /\.json$/i.test(filename) || (!filename && /^\s*(?:\[|\{)/.test(text));
    const tsv = /\.tsv$/i.test(filename) || (!/\.csv$/i.test(filename) && /^[^\r\n]*\t/.test(text));
    const [header, ...rows] = json ? jsonRecords(text) : delimitedRecords(text, tsv ? '\t' : ',');
    if (!header || !rows.length) throw new Error('请提供表头和至少一行数据。');
    const names = header.map((name) => name.trim());
    if (names.some((name) => !/^[A-Za-z_][A-Za-z0-9_]{0,127}$/.test(name))) {
      throw new Error('字段名须以英文字母或下划线开头，只含字母、数字和下划线，最多 128 个字符。');
    }
    if (new Set(names.map((name) => name.toLowerCase())).size !== names.length) throw new Error('字段名不能重复。');
    const invalid = rows.findIndex((row) => row.length !== names.length);
    if (invalid >= 0) throw new Error(`第 ${invalid + 1} 行数据的列数与表头不符。`);
    const columns = names.map((name, i) => ({ name, inferredType: inferType(rows.map((r) => r[i]).filter(Boolean)) }));
    return { columns, rows };
  } catch (error) {
    return { columns: [], rows: [], error: error instanceof Error && !(error instanceof SyntaxError)
      ? error.message : 'JSON 格式有误，请使用对象数组。' };
  }
}
