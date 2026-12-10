import type { ColumnType } from '../types';
import type { Expr } from './ast';

/** Numeric type promotion: double wins over decimal, decimal over bigint, bigint over int. */
export function promoteNumeric(left: ColumnType, right: ColumnType): ColumnType {
  if (left === 'double' || right === 'double') return 'double';
  if (left === 'decimal' || right === 'decimal') return 'decimal';
  if (left === 'bigint' || right === 'bigint') return 'bigint';
  if (left === 'int' || right === 'int') return 'int';
  if (left === 'null') return right;
  if (right === 'null') return left;
  return 'double';
}

export function isNumericType(type: ColumnType): boolean {
  return type === 'int' || type === 'bigint' || type === 'double' || type === 'decimal';
}

/** Infers the result type of an expression. Column references must be resolved already. */
export function inferExprType(expr: Expr, functionReturnType: (name: string, args: ColumnType[]) => ColumnType): ColumnType {
  switch (expr.kind) {
    case 'literal':
      return expr.type;
    case 'column':
      return expr.resolvedType ?? 'null';
    case 'star':
      return 'null';
    case 'binary':
      if (expr.op === '+' || expr.op === '-' || expr.op === '*' || expr.op === '/' || expr.op === '%') {
        if (expr.op === '/') return 'double';
        return promoteNumeric(inferExprType(expr.left, functionReturnType), inferExprType(expr.right, functionReturnType));
      }
      return 'boolean';
    case 'unary':
      if (expr.op === 'NOT') return 'boolean';
      return inferExprType(expr.operand, functionReturnType);
    case 'function':
      return functionReturnType(
        expr.name,
        expr.args.map((arg) => inferExprType(arg, functionReturnType)),
      );
    case 'case': {
      const first = expr.whens[0];
      return first ? inferExprType(first.then, functionReturnType) : 'null';
    }
    case 'cast':
      return expr.toType;
    case 'isnull':
    case 'in':
    case 'between':
      return 'boolean';
    default:
      return 'null';
  }
}

/** Renders an expression the way it is used as a result column name. */
export function renderExpr(expr: Expr): string {
  switch (expr.kind) {
    case 'literal':
      if (expr.value === null) return 'NULL';
      if (typeof expr.value === 'string') return `'${expr.value}'`;
      return String(expr.value);
    case 'column':
      return expr.parts[expr.parts.length - 1];
    case 'star':
      return '*';
    case 'binary':
      return `${renderExpr(expr.left)} ${expr.op} ${renderExpr(expr.right)}`;
    case 'unary':
      return expr.op === 'NOT' ? `NOT ${renderExpr(expr.operand)}` : `-${renderExpr(expr.operand)}`;
    case 'function': {
      const args = expr.star ? '*' : expr.args.map(renderExpr).join(', ');
      return `${expr.name}(${args})`;
    }
    case 'case': {
      const branches = expr.whens
        .map((branch) => `WHEN ${renderExpr(branch.when)} THEN ${renderExpr(branch.then)}`)
        .join(' ');
      return `CASE ${branches}${expr.else ? ` ELSE ${renderExpr(expr.else)}` : ''} END`;
    }
    case 'cast':
      return `CAST(${renderExpr(expr.expr)} AS ${expr.toType.toUpperCase()})`;
    case 'isnull':
      return `${renderExpr(expr.expr)} IS ${expr.negated ? 'NOT ' : ''}NULL`;
    case 'in':
      return `${renderExpr(expr.expr)} ${expr.negated ? 'NOT ' : ''}IN (${expr.list.map(renderExpr).join(', ')})`;
    case 'between':
      return `${renderExpr(expr.expr)} ${expr.negated ? 'NOT ' : ''}BETWEEN ${renderExpr(expr.low)} AND ${renderExpr(expr.high)}`;
    default:
      return 'expr';
  }
}
