import type { ColumnType } from '../types';

export type BinaryOperator =
  | '+'
  | '-'
  | '*'
  | '/'
  | '%'
  | '='
  | '!='
  | '<>'
  | '<'
  | '<='
  | '>'
  | '>='
  | 'AND'
  | 'OR'
  | 'LIKE';

export interface LiteralExpr {
  kind: 'literal';
  value: unknown;
  type: ColumnType;
  pos: number;
}

export interface ColumnExpr {
  kind: 'column';
  /** Identifier parts, e.g. `['c', 'name']` for `c.name`. */
  parts: string[];
  pos: number;
  /** Index inside the relation, filled in during planning. */
  resolvedIndex?: number;
  resolvedType?: ColumnType;
}

export interface BinaryExpr {
  kind: 'binary';
  op: BinaryOperator;
  left: Expr;
  right: Expr;
  pos: number;
}

export interface UnaryExpr {
  kind: 'unary';
  op: '-' | '+' | 'NOT';
  operand: Expr;
  pos: number;
}

export interface FunctionExpr {
  kind: 'function';
  name: string;
  args: Expr[];
  distinct: boolean;
  star: boolean;
  pos: number;
  /** Identifier of the aggregate call, filled in during planning. */
  aggId?: number;
}

export interface CaseExpr {
  kind: 'case';
  operand: Expr | null;
  whens: { when: Expr; then: Expr }[];
  else: Expr | null;
  pos: number;
}

export interface CastExpr {
  kind: 'cast';
  expr: Expr;
  toType: ColumnType;
  pos: number;
}

export interface IsNullExpr {
  kind: 'isnull';
  expr: Expr;
  negated: boolean;
  pos: number;
}

export interface InExpr {
  kind: 'in';
  expr: Expr;
  list: Expr[];
  negated: boolean;
  pos: number;
}

export interface BetweenExpr {
  kind: 'between';
  expr: Expr;
  low: Expr;
  high: Expr;
  negated: boolean;
  pos: number;
}

export interface StarExpr {
  kind: 'star';
  pos: number;
}

export type Expr =
  | LiteralExpr
  | ColumnExpr
  | BinaryExpr
  | UnaryExpr
  | FunctionExpr
  | CaseExpr
  | CastExpr
  | IsNullExpr
  | InExpr
  | BetweenExpr
  | StarExpr;

export interface SelectItem {
  expr: Expr;
  alias?: string;
  /** `*` or `t.*` */
  star: boolean;
  /** Qualifier of a `t.*` item. */
  qualifier?: string;
}

export interface TableSource {
  kind: 'table' | 'range' | 'values';
  /** Identifiers of a table reference. */
  nameParts?: string[];
  /** Arguments of `range(...)`. */
  args?: Expr[];
  /** Rows of a `VALUES` clause. */
  rows?: Expr[][];
  alias?: string;
  /** Column aliases of `VALUES (...), (...) AS t(a, b)`. */
  columnAliases?: string[];
  pos: number;
}

export type JoinType = 'inner' | 'left' | 'right' | 'full' | 'cross';

export interface JoinClause {
  joinType: JoinType;
  source: TableSource;
  on: Expr | null;
  pos: number;
}

export interface FromClause {
  source: TableSource;
  joins: JoinClause[];
}

export interface OrderItem {
  expr: Expr;
  asc: boolean;
  nullsFirst: boolean;
}

export interface SelectStatement {
  kind: 'select';
  distinct: boolean;
  items: SelectItem[];
  from: FromClause | null;
  where: Expr | null;
  groupBy: Expr[];
  having: Expr | null;
  orderBy: OrderItem[];
  limit: Expr | null;
  offset: Expr | null;
  union: { all: boolean; next: SelectStatement } | null;
  pos: number;
}

export interface ShowCatalogsStatement {
  kind: 'showCatalogs';
  pos: number;
}

export interface ShowSchemasStatement {
  kind: 'showSchemas';
  catalog: string | null;
  pos: number;
}

export interface ShowTablesStatement {
  kind: 'showTables';
  catalog: string | null;
  schema: string | null;
  pos: number;
}

export interface DescribeStatement {
  kind: 'describe';
  nameParts: string[];
  pos: number;
}

export interface ExplainStatement {
  kind: 'explain';
  statement: Statement;
  pos: number;
}

export interface UseStatement {
  kind: 'use';
  nameParts: string[];
  pos: number;
}

export interface CreateStatement {
  kind: 'createTable' | 'createView';
  nameParts: string[];
  select: SelectStatement;
  replace: boolean;
  ifNotExists: boolean;
  pos: number;
  /** Absolute offsets of the source text of the `AS <select>` part. */
  selectStart: number;
  selectEnd: number;
}

export interface DropStatement {
  kind: 'dropTable';
  nameParts: string[];
  ifExists: boolean;
  pos: number;
}

export type Statement =
  | SelectStatement
  | ShowCatalogsStatement
  | ShowSchemasStatement
  | ShowTablesStatement
  | DescribeStatement
  | ExplainStatement
  | UseStatement
  | CreateStatement
  | DropStatement;
