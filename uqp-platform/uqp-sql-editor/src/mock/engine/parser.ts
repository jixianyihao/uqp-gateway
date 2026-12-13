import type { ColumnType } from '../types';
import type {
  BinaryOperator,
  CaseExpr,
  CreateStatement,
  DescribeStatement,
  DropStatement,
  Expr,
  ExplainStatement,
  FromClause,
  JoinClause,
  JoinType,
  LiteralExpr,
  OrderItem,
  SelectItem,
  SelectStatement,
  ShowCatalogsStatement,
  ShowSchemasStatement,
  ShowTablesStatement,
  Statement,
  TableSource,
  UseStatement,
} from './ast';
import { tokenize, type Token } from './tokenizer';

export type ParameterValues = Record<string, string | number | boolean | null>;

export class SqlError extends Error {
  readonly code: string;
  readonly pos: number;

  constructor(code: string, message: string, pos: number) {
    super(message);
    this.name = 'SqlError';
    this.code = code;
    this.pos = pos;
  }
}

export const RESERVED_KEYWORDS = new Set([
  'ALL', 'AND', 'AS', 'ASC', 'BETWEEN', 'BY', 'CASE', 'CAST', 'CATALOGS', 'CROSS', 'DESC',
  'DESCRIBE', 'DISTINCT', 'DROP', 'ELSE', 'END', 'EXISTS', 'EXPLAIN', 'FALSE', 'FIRST',
  'FROM', 'FULL', 'GROUP', 'HAVING', 'IF', 'IN', 'INNER', 'IS', 'JOIN', 'LAST', 'LEFT',
  'LIKE', 'LIMIT', 'NOT', 'NULL', 'NULLS', 'OFFSET', 'ON', 'OR', 'ORDER', 'OUTER', 'REPLACE',
  'RIGHT', 'SCHEMAS', 'SELECT', 'SHOW', 'TABLE', 'TABLES', 'THEN', 'TRUE', 'UNION', 'USE',
  'USING', 'VALUES', 'VIEW', 'WHEN', 'WHERE', 'WITH',
]);

/**
 * Keywords that may follow a bare alias. An identifier that is followed by one
 * of them is an alias, everything else is a syntax error - this keeps typos
 * such as `FROMM` reported at the right position.
 */
const ALIAS_FOLLOWERS = new Set([
  'AND', 'AS', 'BY', 'CROSS', 'FROM', 'FULL', 'GROUP', 'HAVING', 'INNER', 'JOIN', 'LEFT',
  'LIMIT', 'OFFSET', 'ON', 'OR', 'ORDER', 'OUTER', 'RIGHT', 'SELECT', 'UNION', 'USING',
  'VALUES', 'WHERE',
]);

const TYPE_NAMES: Record<string, ColumnType> = {
  INT: 'int',
  INTEGER: 'int',
  TINYINT: 'int',
  SMALLINT: 'int',
  BIGINT: 'bigint',
  LONG: 'bigint',
  DOUBLE: 'double',
  FLOAT: 'double',
  REAL: 'double',
  DECIMAL: 'decimal',
  NUMERIC: 'decimal',
  STRING: 'string',
  VARCHAR: 'string',
  CHAR: 'string',
  TEXT: 'string',
  BOOLEAN: 'boolean',
  DATE: 'date',
  TIMESTAMP: 'timestamp',
  DATETIME: 'timestamp',
  BINARY: 'binary',
  ARRAY: 'array',
  MAP: 'map',
  STRUCT: 'struct',
  INTERVAL: 'interval',
};

function literalTypeOf(value: string | number | boolean | null | undefined): ColumnType {
  if (value === null || value === undefined) return 'null';
  if (typeof value === 'boolean') return 'boolean';
  if (typeof value === 'number') return Number.isInteger(value) ? 'int' : 'double';
  return 'string';
}

class Parser {
  private readonly tokens: Token[];
  private readonly parameters: ParameterValues;
  private index = 0;
  private lastEnd = 0;

  constructor(tokens: Token[], parameters: ParameterValues) {
    this.tokens = tokens;
    this.parameters = parameters;
  }

  // ---------------------------------------------------------------- helpers

  private peek(offset = 0): Token {
    const position = Math.min(this.index + offset, this.tokens.length - 1);
    return this.tokens[position];
  }

  private next(): Token {
    const token = this.tokens[this.index];
    if (token.kind !== 'eof') this.index += 1;
    this.lastEnd = token.end;
    return token;
  }

  private atEnd(): boolean {
    return this.peek().kind === 'eof';
  }

  /** Fails when the statement was not consumed completely. */
  ensureFinished(): void {
    if (!this.atEnd()) this.fail();
  }

  private isKeyword(word: string, offset = 0): boolean {
    const token = this.peek(offset);
    return token.kind === 'ident' && token.text.toUpperCase() === word;
  }

  private isPunct(text: string, offset = 0): boolean {
    const token = this.peek(offset);
    return token.kind === 'punct' && token.text === text;
  }

  private eatKeyword(word: string): boolean {
    if (!this.isKeyword(word)) return false;
    this.index += 1;
    return true;
  }

  private eatPunct(text: string): boolean {
    if (!this.isPunct(text)) return false;
    this.index += 1;
    return true;
  }

  private expectKeyword(word: string): Token {
    if (!this.isKeyword(word)) this.fail();
    return this.next();
  }

  private expectPunct(text: string): Token {
    if (!this.isPunct(text)) this.fail();
    return this.next();
  }

  private fail(token: Token = this.peek()): never {
    throw new SqlError('PARSE_SYNTAX_ERROR', `Syntax error at or near '${token.text}'`, token.start);
  }

  private identifier(token: Token): string {
    if (token.kind === 'quotedIdent') return String(token.value ?? '');
    return token.text;
  }

  // ------------------------------------------------------------ statements

  parseStatement(): Statement {
    const token = this.peek();
    if (token.kind !== 'ident') this.fail(token);
    switch (token.text.toUpperCase()) {
      case 'SELECT':
        return this.parseSelect();
      case 'SHOW':
        return this.parseShow();
      case 'DESCRIBE':
      case 'DESC':
        return this.parseDescribe();
      case 'EXPLAIN':
        return this.parseExplain();
      case 'USE':
        return this.parseUse();
      case 'CREATE':
        return this.parseCreate();
      case 'DROP':
        return this.parseDrop();
      default:
        throw new SqlError(
          'UNSUPPORTED_STATEMENT',
          `Unsupported statement \`${token.text}\`.`,
          token.start,
        );
    }
  }

  private parseSelect(): SelectStatement {
    const selectToken = this.next();
    const distinct = this.eatKeyword('DISTINCT');
    const items = this.parseSelectItems();

    let from: FromClause | null = null;
    if (this.eatKeyword('FROM')) from = this.parseFrom();

    let where: Expr | null = null;
    if (this.eatKeyword('WHERE')) where = this.parseExpr();

    const groupBy: Expr[] = [];
    if (this.isKeyword('GROUP')) {
      this.next();
      this.expectKeyword('BY');
      do {
        groupBy.push(this.parseExpr());
      } while (this.eatPunct(','));
    }

    let having: Expr | null = null;
    if (this.eatKeyword('HAVING')) having = this.parseExpr();

    const orderBy: OrderItem[] = [];
    if (this.isKeyword('ORDER')) {
      this.next();
      this.expectKeyword('BY');
      do {
        orderBy.push(this.parseOrderItem());
      } while (this.eatPunct(','));
    }

    let limit: Expr | null = null;
    if (this.eatKeyword('LIMIT')) limit = this.parseExpr();

    let offset: Expr | null = null;
    if (this.eatKeyword('OFFSET')) offset = this.parseExpr();

    let union: SelectStatement['union'] = null;
    if (this.isKeyword('UNION')) {
      this.next();
      const all = this.eatKeyword('ALL');
      union = { all, next: this.parseSelect() };
    }

    return {
      kind: 'select',
      distinct,
      items,
      from,
      where,
      groupBy,
      having,
      orderBy,
      limit,
      offset,
      union,
      pos: selectToken.start,
    };
  }

  private parseSelectItems(): SelectItem[] {
    const items: SelectItem[] = [];
    do {
      items.push(this.parseSelectItem());
    } while (this.eatPunct(','));
    return items;
  }

  private parseSelectItem(): SelectItem {
    if (this.isPunct('*')) {
      const starToken = this.next();
      return { expr: { kind: 'star', pos: starToken.start }, star: true };
    }
    if (
      this.peek().kind === 'ident' &&
      this.isPunct('.', 1) &&
      this.isPunct('*', 2)
    ) {
      const qualifierToken = this.next();
      this.next();
      this.next();
      return {
        expr: { kind: 'star', pos: qualifierToken.start },
        star: true,
        qualifier: this.identifier(qualifierToken),
      };
    }

    const expr = this.parseExpr();
    let alias: string | undefined;
    if (this.eatKeyword('AS')) {
      const aliasToken = this.next();
      if (aliasToken.kind !== 'ident' && aliasToken.kind !== 'quotedIdent') this.fail(aliasToken);
      alias = this.identifier(aliasToken);
    } else if (this.isBareAlias()) {
      const aliasToken = this.next();
      alias = this.identifier(aliasToken);
    }
    return { expr, alias, star: false };
  }

  /**
   * True when the current token can be consumed as an alias of the previous
   * expression. Only identifiers that are directly followed by a clause
   * keyword qualify, so `SELECT 1 FROMM t` reports an error at `FROMM`.
   */
  private isBareAlias(): boolean {
    const token = this.peek();
    if (token.kind !== 'ident' && token.kind !== 'quotedIdent') return false;
    if (RESERVED_KEYWORDS.has(token.text.toUpperCase())) return false;
    const after = this.peek(1);
    if (after.kind === 'eof') return true;
    if (after.kind === 'punct' && (after.text === ',' || after.text === ';')) return true;
    if (after.kind === 'ident' && ALIAS_FOLLOWERS.has(after.text.toUpperCase())) return true;
    return false;
  }
  private parseOrderItem(): OrderItem {
    const expr = this.parseExpr();
    let asc = true;
    if (this.eatKeyword('ASC')) asc = true;
    else if (this.eatKeyword('DESC')) asc = false;
    // Spark orders NULLs first for ASC and last for DESC.
    let nullsFirst = asc;
    if (this.eatKeyword('NULLS')) {
      if (this.eatKeyword('FIRST')) nullsFirst = true;
      else if (this.eatKeyword('LAST')) nullsFirst = false;
      else this.fail();
    }
    return { expr, asc, nullsFirst };
  }

  private parseFrom(): FromClause {
    const source = this.parseTableSource();
    const joins: JoinClause[] = [];
    for (;;) {
      const joinType = this.tryParseJoinType();
      if (!joinType) break;
      const joinToken = this.peek();
      const joinSource = this.parseTableSource();
      let on: Expr | null = null;
      if (this.eatKeyword('ON')) on = this.parseExpr();
      joins.push({ joinType, source: joinSource, on, pos: joinToken.start });
    }
    return { source, joins };
  }

  private tryParseJoinType(): JoinType | null {
    if (this.isKeyword('INNER')) {
      this.next();
      this.expectKeyword('JOIN');
      return 'inner';
    }
    if (this.isKeyword('CROSS')) {
      this.next();
      this.expectKeyword('JOIN');
      return 'cross';
    }
    if (this.isKeyword('LEFT')) {
      this.next();
      this.eatKeyword('OUTER');
      this.expectKeyword('JOIN');
      return 'left';
    }
    if (this.isKeyword('RIGHT')) {
      this.next();
      this.eatKeyword('OUTER');
      this.expectKeyword('JOIN');
      return 'right';
    }
    if (this.isKeyword('FULL')) {
      this.next();
      this.eatKeyword('OUTER');
      this.expectKeyword('JOIN');
      return 'full';
    }
    if (this.eatKeyword('JOIN')) return 'inner';
    return null;
  }

  private parseTableSource(): TableSource {
    const token = this.peek();

    if (token.kind === 'ident' && token.text.toUpperCase() === 'RANGE' && this.isPunct('(', 1)) {
      this.next();
      this.next();
      const args: Expr[] = [];
      if (!this.isPunct(')')) {
        do {
          args.push(this.parseExpr());
        } while (this.eatPunct(','));
      }
      this.expectPunct(')');
      const alias = this.parseOptionalAlias();
      return { kind: 'range', args, alias, pos: token.start };
    }

    if (token.kind === 'ident' && token.text.toUpperCase() === 'VALUES') {
      this.next();
      const rows: Expr[][] = [];
      do {
        this.expectPunct('(');
        const row: Expr[] = [];
        if (!this.isPunct(')')) {
          do {
            row.push(this.parseExpr());
          } while (this.eatPunct(','));
        }
        this.expectPunct(')');
        rows.push(row);
      } while (this.eatPunct(','));
      let alias: string | undefined;
      let columnAliases: string[] | undefined;
      if (this.eatKeyword('AS')) {
        const aliasToken = this.next();
        if (aliasToken.kind !== 'ident' && aliasToken.kind !== 'quotedIdent') this.fail(aliasToken);
        alias = this.identifier(aliasToken);
        if (this.isPunct('(')) {
          this.next();
          columnAliases = [];
          do {
            const columnToken = this.next();
            if (columnToken.kind !== 'ident' && columnToken.kind !== 'quotedIdent') {
              this.fail(columnToken);
            }
            columnAliases.push(this.identifier(columnToken));
          } while (this.eatPunct(','));
          this.expectPunct(')');
        }
      }
      return { kind: 'values', rows, alias, columnAliases, pos: token.start };
    }

    const parts = this.parseIdentifierPath();
    const alias = this.parseOptionalAlias();
    return { kind: 'table', nameParts: parts, alias, pos: token.start };
  }

  private parseOptionalAlias(): string | undefined {
    if (this.eatKeyword('AS')) {
      const aliasToken = this.next();
      if (aliasToken.kind !== 'ident' && aliasToken.kind !== 'quotedIdent') this.fail(aliasToken);
      return this.identifier(aliasToken);
    }
    const token = this.peek();
    if (token.kind === 'quotedIdent') {
      this.next();
      return this.identifier(token);
    }
    if (token.kind === 'ident' && !RESERVED_KEYWORDS.has(token.text.toUpperCase())) {
      this.next();
      return this.identifier(token);
    }
    return undefined;
  }

  private parseIdentifierPath(): string[] {
    const parts: string[] = [];
    const token = this.next();
    if (token.kind !== 'ident' && token.kind !== 'quotedIdent') this.fail(token);
    parts.push(this.identifier(token));
    while (this.isPunct('.')) {
      this.next();
      const next = this.next();
      if (next.kind !== 'ident' && next.kind !== 'quotedIdent') this.fail(next);
      parts.push(this.identifier(next));
    }
    return parts;
  }

  private parseShow():
    | ShowCatalogsStatement
    | ShowSchemasStatement
    | ShowTablesStatement {
    const showToken = this.next();
    if (this.eatKeyword('CATALOGS')) {
      return { kind: 'showCatalogs', pos: showToken.start };
    }
    if (this.eatKeyword('SCHEMAS') || this.eatKeyword('DATABASES')) {
      let catalog: string | null = null;
      if (this.eatKeyword('IN') || this.eatKeyword('FROM')) {
        const parts = this.parseIdentifierPath();
        catalog = parts[0] ?? null;
      }
      return { kind: 'showSchemas', catalog, pos: showToken.start };
    }
    if (this.eatKeyword('TABLES')) {
      let catalog: string | null = null;
      let schema: string | null = null;
      if (this.eatKeyword('IN') || this.eatKeyword('FROM')) {
        const parts = this.parseIdentifierPath();
        if (parts.length >= 2) {
          catalog = parts[0];
          schema = parts[1];
        } else if (parts.length === 1) {
          schema = parts[0];
        }
      }
      return { kind: 'showTables', catalog, schema, pos: showToken.start };
    }
    return this.fail();
  }

  private parseDescribe(): DescribeStatement {
    const describeToken = this.next();
    this.eatKeyword('TABLE');
    const nameParts = this.parseIdentifierPath();
    return { kind: 'describe', nameParts, pos: describeToken.start };
  }

  private parseExplain(): ExplainStatement {
    const explainToken = this.next();
    const statement = this.parseStatement();
    return { kind: 'explain', statement, pos: explainToken.start };
  }

  private parseUse(): UseStatement {
    const useToken = this.next();
    const nameParts = this.parseIdentifierPath();
    return { kind: 'use', nameParts, pos: useToken.start };
  }

  private parseCreate(): CreateStatement {
    const createToken = this.next();
    let replace = false;
    if (this.isKeyword('OR') && this.isKeyword('REPLACE', 1)) {
      this.next();
      this.next();
      replace = true;
    }
    let kind: 'createTable' | 'createView';
    if (this.eatKeyword('TABLE')) kind = 'createTable';
    else if (this.eatKeyword('VIEW')) kind = 'createView';
    else return this.fail();
    let ifNotExists = false;
    if (this.isKeyword('IF') && this.isKeyword('NOT', 1) && this.isKeyword('EXISTS', 2)) {
      this.next();
      this.next();
      this.next();
      ifNotExists = true;
    }
    const nameParts = this.parseIdentifierPath();
    this.expectKeyword('AS');
    const selectStart = this.peek().start;
    const select = this.parseSelect();
    const selectEnd = this.lastEnd;
    return { kind, nameParts, select, replace, ifNotExists, pos: createToken.start, selectStart, selectEnd };
  }

  private parseDrop(): DropStatement {
    const dropToken = this.next();
    if (!this.eatKeyword('TABLE')) this.fail();
    let ifExists = false;
    if (this.isKeyword('IF') && this.isKeyword('EXISTS', 1)) {
      this.next();
      this.next();
      ifExists = true;
    }
    const nameParts = this.parseIdentifierPath();
    return { kind: 'dropTable', nameParts, ifExists, pos: dropToken.start };
  }

  // ----------------------------------------------------------- expressions

  parseExpr(): Expr {
    return this.parseOr();
  }

  private parseOr(): Expr {
    let left = this.parseAnd();
    while (this.isKeyword('OR')) {
      const operator = this.next();
      const right = this.parseAnd();
      left = { kind: 'binary', op: 'OR', left, right, pos: operator.start };
    }
    return left;
  }

  private parseAnd(): Expr {
    let left = this.parseNot();
    while (this.isKeyword('AND')) {
      const operator = this.next();
      const right = this.parseNot();
      left = { kind: 'binary', op: 'AND', left, right, pos: operator.start };
    }
    return left;
  }

  private parseNot(): Expr {
    if (this.isKeyword('NOT')) {
      const operator = this.next();
      return { kind: 'unary', op: 'NOT', operand: this.parseNot(), pos: operator.start };
    }
    return this.parseComparison();
  }

  private parseComparison(): Expr {
    let left = this.parseAdditive();

    for (;;) {
      if (this.isPunct('=')) {
        const operator = this.next();
        left = { kind: 'binary', op: '=', left, right: this.parseAdditive(), pos: operator.start };
        continue;
      }
      if (this.isPunct('!=') || this.isPunct('<>')) {
        const operator = this.next();
        left = { kind: 'binary', op: '!=', left, right: this.parseAdditive(), pos: operator.start };
        continue;
      }
      if (this.isPunct('<')) {
        const operator = this.next();
        left = { kind: 'binary', op: '<', left, right: this.parseAdditive(), pos: operator.start };
        continue;
      }
      if (this.isPunct('<=')) {
        const operator = this.next();
        left = { kind: 'binary', op: '<=', left, right: this.parseAdditive(), pos: operator.start };
        continue;
      }
      if (this.isPunct('>')) {
        const operator = this.next();
        left = { kind: 'binary', op: '>', left, right: this.parseAdditive(), pos: operator.start };
        continue;
      }
      if (this.isPunct('>=')) {
        const operator = this.next();
        left = { kind: 'binary', op: '>=', left, right: this.parseAdditive(), pos: operator.start };
        continue;
      }
      if (this.isKeyword('IS')) {
        const operator = this.next();
        const negated = this.eatKeyword('NOT');
        this.expectKeyword('NULL');
        left = { kind: 'isnull', expr: left, negated, pos: operator.start };
        continue;
      }
      if (this.isKeyword('LIKE') || (this.isKeyword('NOT') && this.isKeyword('LIKE', 1))) {
        const negated = this.eatKeyword('NOT');
        const operator = this.next();
        const right = this.parseAdditive();
        const like: Expr = { kind: 'binary', op: 'LIKE', left, right, pos: operator.start };
        left = negated ? { kind: 'unary', op: 'NOT', operand: like, pos: operator.start } : like;
        continue;
      }
      if (this.isKeyword('IN') || (this.isKeyword('NOT') && this.isKeyword('IN', 1))) {
        const negated = this.eatKeyword('NOT');
        const operator = this.next();
        this.expectPunct('(');
        const list: Expr[] = [];
        if (!this.isPunct(')')) {
          do {
            list.push(this.parseExpr());
          } while (this.eatPunct(','));
        }
        this.expectPunct(')');
        left = { kind: 'in', expr: left, list, negated, pos: operator.start };
        continue;
      }
      if (this.isKeyword('BETWEEN') || (this.isKeyword('NOT') && this.isKeyword('BETWEEN', 1))) {
        const negated = this.eatKeyword('NOT');
        const operator = this.next();
        const low = this.parseAdditive();
        this.expectKeyword('AND');
        const high = this.parseAdditive();
        left = { kind: 'between', expr: left, low, high, negated, pos: operator.start };
        continue;
      }
      break;
    }

    return left;
  }

  private parseAdditive(): Expr {
    let left = this.parseMultiplicative();
    while (this.isPunct('+') || this.isPunct('-')) {
      const operator = this.next();
      const right = this.parseMultiplicative();
      left = {
        kind: 'binary',
        op: operator.text as '+' | '-',
        left,
        right,
        pos: operator.start,
      };
    }
    return left;
  }

  private parseMultiplicative(): Expr {
    let left = this.parseUnary();
    while (this.isPunct('*') || this.isPunct('/') || this.isPunct('%')) {
      const operator = this.next();
      const right = this.parseUnary();
      left = {
        kind: 'binary',
        op: operator.text as '*' | '/' | '%',
        left,
        right,
        pos: operator.start,
      };
    }
    return left;
  }

  private parseUnary(): Expr {
    if (this.isPunct('-')) {
      const operator = this.next();
      return { kind: 'unary', op: '-', operand: this.parseUnary(), pos: operator.start };
    }
    if (this.isPunct('+')) {
      const operator = this.next();
      return { kind: 'unary', op: '+', operand: this.parseUnary(), pos: operator.start };
    }
    return this.parsePrimary();
  }

  private parsePrimary(): Expr {
    const token = this.peek();

    if (token.kind === 'number') {
      this.next();
      const value = Number(token.value ?? 0);
      return {
        kind: 'literal',
        value,
        type: Number.isInteger(value) ? 'int' : 'double',
        pos: token.start,
      };
    }
    if (token.kind === 'string') {
      this.next();
      return { kind: 'literal', value: token.value ?? '', type: 'string', pos: token.start };
    }
    if (token.kind === 'param') {
      this.next();
      return this.parseParameter(token);
    }
    if (token.kind === 'punct' && token.text === '(') {
      this.next();
      const expr = this.parseExpr();
      this.expectPunct(')');
      return expr;
    }
    if (token.kind === 'punct' && token.text === '*') {
      this.next();
      return { kind: 'star', pos: token.start };
    }

    if (token.kind === 'ident') {
      const upper = token.text.toUpperCase();

      if (upper === 'NULL') {
        this.next();
        return { kind: 'literal', value: null, type: 'null', pos: token.start };
      }
      if (upper === 'TRUE') {
        this.next();
        return { kind: 'literal', value: true, type: 'boolean', pos: token.start };
      }
      if (upper === 'FALSE') {
        this.next();
        return { kind: 'literal', value: false, type: 'boolean', pos: token.start };
      }
      if ((upper === 'DATE' || upper === 'TIMESTAMP') && this.peek(1).kind === 'string') {
        const keyword = this.next();
        const literal = this.next();
        const text = String(literal.value ?? '');
        const value = upper === 'DATE' ? text.slice(0, 10) : text.replace('T', ' ').slice(0, 19);
        return {
          kind: 'literal',
          value,
          type: upper === 'DATE' ? 'date' : 'timestamp',
          pos: keyword.start,
        };
      }
      if (upper === 'CASE') return this.parseCase();
      if (upper === 'CAST') return this.parseCast();
      if (this.isPunct('(', 1)) return this.parseFunctionCall();
      return this.parseColumnRef();
    }

    return this.fail(token);
  }

  private parseParameter(token: Token): LiteralExpr {
    const name = String(token.value ?? '');
    if (!Object.prototype.hasOwnProperty.call(this.parameters, name)) {
      throw new SqlError(
        'PARAMETER_NOT_FOUND',
        `Parameter \`${name}\` cannot be found.`,
        token.start,
      );
    }
    const value = this.parameters[name];
    return {
      kind: 'literal',
      value: value === undefined ? null : value,
      type: literalTypeOf(value),
      pos: token.start,
    };
  }

  private parseColumnRef(): Expr {
    const parts: string[] = [];
    const first = this.next();
    parts.push(this.identifier(first));
    while (this.isPunct('.')) {
      this.next();
      const next = this.next();
      if (next.kind !== 'ident' && next.kind !== 'quotedIdent') this.fail(next);
      parts.push(this.identifier(next));
    }
    return { kind: 'column', parts, pos: first.start };
  }

  private parseFunctionCall(): Expr {
    const nameToken = this.next();
    const name = this.identifier(nameToken);
    this.expectPunct('(');
    let distinct = false;
    let star = false;
    const args: Expr[] = [];
    if (this.isPunct('*')) {
      this.next();
      star = true;
    } else if (!this.isPunct(')')) {
      if (this.eatKeyword('DISTINCT')) distinct = true;
      do {
        args.push(this.parseExpr());
      } while (this.eatPunct(','));
    }
    this.expectPunct(')');
    return { kind: 'function', name, args, distinct, star, pos: nameToken.start };
  }

  private parseCase(): CaseExpr {
    const caseToken = this.next();
    let operand: Expr | null = null;
    if (!this.isKeyword('WHEN')) operand = this.parseExpr();
    const whens: { when: Expr; then: Expr }[] = [];
    while (this.isKeyword('WHEN')) {
      this.next();
      const when = this.parseExpr();
      this.expectKeyword('THEN');
      const then = this.parseExpr();
      whens.push({ when, then });
    }
    let elseExpr: Expr | null = null;
    if (this.eatKeyword('ELSE')) elseExpr = this.parseExpr();
    this.expectKeyword('END');
    return { kind: 'case', operand, whens, else: elseExpr, pos: caseToken.start };
  }

  private parseCast(): Expr {
    const castToken = this.next();
    this.expectPunct('(');
    const expr = this.parseExpr();
    this.expectKeyword('AS');
    const toType = this.parseTypeName();
    this.expectPunct(')');
    return { kind: 'cast', expr, toType, pos: castToken.start };
  }

  private parseTypeName(): ColumnType {
    const token = this.next();
    if (token.kind !== 'ident' && token.kind !== 'quotedIdent') this.fail(token);
    const name = this.identifier(token).toUpperCase();
    if (this.isPunct('(')) {
      this.next();
      while (!this.isPunct(')') && !this.atEnd()) this.next();
      this.eatPunct(')');
    }
    return TYPE_NAMES[name] ?? 'string';
  }
}

/** Parses a single statement. `baseOffset` is the offset inside the original script. */
export function parseStatement(
  text: string,
  baseOffset: number,
  parameters: ParameterValues = {},
): Statement {
  const parser = new Parser(tokenize(text, baseOffset), parameters);
  const statement = parser.parseStatement();
  parser.ensureFinished();
  return statement;
}

export type { BinaryOperator };
