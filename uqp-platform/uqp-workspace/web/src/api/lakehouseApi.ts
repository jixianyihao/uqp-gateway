/**
 * 湖仓平台 API 统一门面导出（底层已按限界上下文拆分为 analytics / engineering / governance / ai / ml / hub 六个独立模块）。
 */
export { toQueryResult, type CompactQueryResult } from './lakehouse/http';
export * from './lakehouse/analytics';
export * from './lakehouse/engineering';
export * from './lakehouse/governance';
export * from './lakehouse/ai';
export * from './lakehouse/ml';
export * from './lakehouse/hub';

import { aiApi } from './lakehouse/ai';
import { analyticsApi } from './lakehouse/analytics';
import { engineeringApi } from './lakehouse/engineering';
import { governanceApi } from './lakehouse/governance';
import { hubApi } from './lakehouse/hub';
import { mlApi } from './lakehouse/ml';

export const lakehouseApi = {
  ...hubApi,
  ...analyticsApi,
  ...engineeringApi,
  ...governanceApi,
  ...aiApi,
  ...mlApi,
};
