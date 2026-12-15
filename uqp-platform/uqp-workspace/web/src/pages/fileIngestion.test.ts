import { describe, expect, it } from 'vitest';
import { parseIngestionFile } from './fileIngestion';

describe('small-file ingestion', () => {
  it.each(['csv', 'tsv', 'json'])('keeps exactly 5,000 rows and rejects row 5,001 without a partial %s import', (format) => {
    const file = (size: number) => {
      const records = Array.from({ length: size }, (_, id) => ({ id, name: 'item' }));
      const sep = format === 'tsv' ? '\t' : ',';
      const text = format === 'json' ? JSON.stringify(records)
        : ['id' + sep + 'name', ...records.map(({ id, name }) => id + sep + name)].join('\r\n');
      return parseIngestionFile(text, 'input.' + format);
    };
    const valid = file(5000);
    expect(valid.error).toBeUndefined();
    expect(valid.rows).toHaveLength(5000);
    expect(valid.rows[4999]).toEqual(['4999', 'item']);
    expect(file(5001)).toMatchObject({ rows: [], columns: [], error: expect.stringContaining('5,000') });
  });

  it('infers from every row and preserves IDs outside the signed integer range', () => {
    const file = parseIngestionFile('id,label,amt\n' + '1,2,3\n'.repeat(200) + '9223372036854775808,unknown,4.5');
    expect(file.columns.map((c) => c.inferredType)).toEqual(['VARCHAR', 'VARCHAR', 'DOUBLE']);
    expect(file.rows[200]).toEqual(['9223372036854775808', 'unknown', '4.5']);
    expect(parseIngestionFile('id\n-9223372036854775808\n9223372036854775807').columns[0].inferredType).toBe('BIGINT');
  });

  it('keeps quoted delimiters, embedded lines, escapes, and empty cells in CSV and TSV', () => {
    expect(parseIngestionFile('\uFEFFid,note,extra\r\n1,"a,b\r\n""c""",\r\n').rows).toEqual([['1', 'a,b\r\n"c"', '']]);
    expect(parseIngestionFile('id\tnote\textra\n1\t"a\tb"\t').rows).toEqual([['1', 'a\tb', '']]);
  });

  it('reads JSON directly in header order without splitting string values', () => {
    const records = [{ id: 1, note: 'a,b\n"quoted"' }, { note: null, id: 2 }];
    expect(parseIngestionFile(JSON.stringify(records)).rows).toEqual([['1', 'a,b\n"quoted"'], ['2', '']]);
  });

  it.each([
    '', 'id', 'a,b\n1,2\n3', 'a,b\n1,2,3', 'a,A\n1,2', 'a,\n1,2', 'a\n"unfinished', 'a\n"x"y', 'a\nx"y',
    '[]', '{', '[{}]', '[null]', '[{"id":1},{"id":2,"extra":3}]', '[{"id":1},{"label":2}]',
    '[{"id":{}}]', '[{"id":[]}]', '[{"id":9007199254740993}]',
  ])('provides no submittable rows for invalid input %s', (raw) => {
    expect(parseIngestionFile(raw)).toMatchObject({ rows: [], columns: [], error: expect.any(String) });
  });

  it('does not reinterpret a malformed JSON file as CSV and rejects excess columns', () => {
    expect(parseIngestionFile('id\n1', 'input.JSON').rows).toEqual([]);
    const many = Array.from({ length: 101 }, (_, i) => 'field' + i).join(',');
    expect(parseIngestionFile(many + '\n' + many).error).toContain('100');
  });
});
