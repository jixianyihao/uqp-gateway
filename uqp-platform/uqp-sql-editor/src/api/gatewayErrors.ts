import { formatDateTime } from '../lib/format';
import type { ErrorGuidance, QueryError } from './WorkspaceBackend';

/**
 * 将 UQP 网关与本地执行引擎的错误码映射为面向企业内部用户的中文诊断与恢复建议。
 * 错误码定义与 uqp-gateway / bd-cli 保持一致。
 */
export function describeGatewayError(error: QueryError): ErrorGuidance {
  const rawMsg = error.message?.trim() || '查询执行失败';
  const bracketed = rawMsg.match(/^\[([A-Z][A-Z0-9_]{1,63})\]\s*([\s\S]*)$/);
  const code = (bracketed ? bracketed[1] : error.code || 'EXECUTION_ERROR').toUpperCase();
  const baseMessage = (bracketed && bracketed[2].trim()) || rawMsg;

  switch (code) {
    case 'CONCURRENCY_GROUP':
    case 'CONCURRENCY_ACCOUNT':
    case 'TENANT_QUOTA_FULL':
    case 'POOL_FULL': {
      const waitSec = error.retryAfterSeconds ?? 5;
      const titleMap: Record<string, string> = {
        CONCURRENCY_GROUP: '资源组并发已满（429）',
        CONCURRENCY_ACCOUNT: '个人并发配额已满（429）',
        TENANT_QUOTA_FULL: '租户并发配额已满（429）',
        POOL_FULL: '资源池全局并发已满（429）',
      };
      return {
        code,
        title: titleMap[code],
        detail: baseMessage,
        suggestion: `建议等待 ${waitSec} 秒后再重试，并先取消无用标签页中的长查询以释放并发槽位；如属大促或高峰期临时需求，可向租户管理员申请临时提额。`,
        retryable: true,
        actionRoute: 'gov-my-resources',
        actionLabel: '查看我的配额与并发',
      };
    }

    case 'CPU_1D':
    case 'CPU_7D':
    case 'SPARK_1D':
    case 'SPARK_7D':
    case 'ACCOUNT_CPU_1D':
    case 'ACCOUNT_CPU_7D':
    case 'ACCOUNT_SPARK_1D':
    case 'ACCOUNT_SPARK_7D': {
      const resetHint = error.resetAt ? `配额预计在 ${formatDateTime(error.resetAt)}（东八区）重置。` : '请等待配额周期重置。';
      return {
        code,
        title: '累计计算配额已用尽（429）',
        detail: baseMessage,
        suggestion: `请勿反复重试。${resetHint}如需紧急恢复查询，请前往治理中心提交临时提额或配额清零申请。`,
        retryable: false,
        actionRoute: 'gov-changes',
        actionLabel: '前往审批与临时提额',
      };
    }

    case 'DDL_APPROVAL_REQUIRED':
      return {
        code,
        title: '生产库表变更需经审批（403）',
        detail: baseMessage,
        suggestion: '沙箱库（sandbox_/tmp_/temp_/dev_）可直接执行 DDL；生产库表变更（含 Iceberg 分区/属性演进、分支与回滚）请点击下方按钮提交表变更审批，由管理员批准后一键凭票执行。',
        retryable: false,
      };

    case 'EXPORT_APPROVAL_REQUIRED':
      return {
        code,
        title: '大批量数据出湖需经审批（403）',
        detail: baseMessage,
        suggestion: '当前结果行数超过免费直出阈值，请提交数据出湖审批，获批后在「审批与主体」凭一次性审批票据下载。',
        retryable: false,
        actionRoute: 'approvals',
        actionLabel: '前往审批与主体',
      };

    case 'ETL_APPROVAL_REQUIRED':
      return {
        code,
        title: '生产 ETL 作业需先通过发布审批（403）',
        detail: baseMessage,
        suggestion: '请在作业列表中为该生产 ETL 绑定有效 OAuth2.0 服务主体并提交发布审批，获批后方可调度运行；修改 SQL 或 Cron 后需重新审批。',
        retryable: false,
        actionRoute: 'approvals',
        actionLabel: '前往审批与主体',
      };

    case 'SELF_APPROVAL_DENIED':
      return {
        code,
        title: '职责分离拦截：禁止自申自批（403）',
        detail: baseMessage,
        suggestion: '当前已启用生产职责分离（SoD），需由同租户其他管理员或平台管理员完成审批。',
        retryable: false,
      };

    case 'PAYLOAD_MISMATCH':
      return {
        code,
        title: '审批载荷防篡改校验失败（403）',
        detail: baseMessage,
        suggestion: '执行内容与审批通过时的 SHA-256 载荷摘要不一致，请按最新内容重新发起审批。',
        retryable: false,
      };

    case 'TABLE_DENIED': {
      const tableList = error.deniedTables?.length ? `被拒绝表：${error.deniedTables.join('、')}。` : '';
      return {
        code,
        title: '缺少数据表访问权限（403）',
        detail: `${tableList}${baseMessage}`,
        suggestion: '请勿重试；请联系数据负责人或在企业权限中心申请对应数据表的读/写数据角色后重新执行。',
        retryable: false,
      };
    }

    case 'SOURCE_NOT_ALLOWED':
      return {
        code,
        title: '当前租户未开放该数据源（403）',
        detail: baseMessage,
        suggestion: '该数据源未列入当前租户的允许清单，请切换其他可用数据源，或由管理员在租户资源配置中申请开通。',
        retryable: false,
        actionRoute: 'gov-my-resources',
        actionLabel: '查看租户允许清单',
      };

    case 'USE_DEDICATED_GATEWAY':
      return {
        code,
        title: '当前租户启用了独占网关（403）',
        detail: error.endpointUrl ? `${baseMessage}（独占入口：${error.endpointUrl}）` : baseMessage,
        suggestion: '当前租户的所有查询须经独占网关路由，工作区服务端会在校验白名单后自动转发；如直连 CLI 请切换至该独占入口地址。',
        retryable: false,
      };

    case 'READ_ONLY_MODE':
      return {
        code,
        title: '只读保护模式已拦截写语句（400）',
        detail: baseMessage,
        suggestion: '当前标签页已开启「只读保护模式（禁写）」，系统已发送 X-Uqp-Read-Only 头阻止写入。请改写为只读 SELECT 查询，或在确认风险与权限后关闭只读保护开关。',
        retryable: false,
        canToggleReadOnly: true,
      };

    case 'PARSE_INCOMPLETE':
      return {
        code,
        title: 'SQL 解析不完整或缺少库名（400）',
        detail: baseMessage,
        suggestion: '请在 SQL 中写明完整的 <catalog>.<schema>.<table>（或 <db>.<table>），或在工具栏选定默认目录与数据库后再执行。',
        retryable: false,
      };

    case 'PARSE_ERROR':
    case 'SYNTAX_ERROR':
      return {
        code,
        title: 'SQL 语法不符合目标引擎方言（400）',
        detail: baseMessage,
        suggestion: '请核对当前选中数据源的引擎类型（Trino 联邦分析或 Spark ETL），并检查表名引号与函数语法。',
        retryable: false,
      };

    case 'MULTI_STATEMENT':
      return {
        code,
        title: '当前模式不支持一次提交多条 SQL（400）',
        detail: baseMessage,
        suggestion: '请选中单条 SQL 语句运行，或将工具栏切换为「仅运行当前语句」。',
        retryable: false,
      };

    case 'UNSUPPORTED_STATEMENT':
      return {
        code,
        title: '语句类型受网关安全策略限制（400）',
        detail: baseMessage,
        suggestion: '网关禁止执行 USE / SET 或受限语句，请通过工具栏切换数据源、目录与默认库（Schema）。',
        retryable: false,
      };

    case 'SYSTEM_TABLE_DENIED':
      return {
        code,
        title: '禁止访问系统库或敏感元信息视图（400）',
        detail: baseMessage,
        suggestion: '系统已拦截对受保护系统库或敏感元信息表的访问，请改查已授权业务库表。',
        retryable: false,
      };

    case 'CROSS_DATASOURCE':
      return {
        code,
        title: '不允许单条 SQL 跨不同数据源联查（400）',
        detail: baseMessage,
        suggestion: '单条语句仅可访问同一个数据源编号（cid）下的目录与表；跨源关联请拆分为分别查询。',
        retryable: false,
      };

    case 'CATALOG_NOT_FOUND':
      return {
        code,
        title: '数据源或 Catalog 未登记/已停用（400）',
        detail: baseMessage,
        suggestion: '请在「数据源与引擎」或工具栏重新刷新目录列表并选择启用中的数据源。',
        retryable: false,
        actionRoute: 'sql-warehouses',
        actionLabel: '查看数据源与引擎',
      };

    case 'SESSION_PROPERTY_DENIED':
      return {
        code,
        title: '会话属性越权被拒（400）',
        detail: baseMessage,
        suggestion: '客户端不可调高网关下发的 X-Trino-Session 查询安全红线参数，请移除非法会话属性设置。',
        retryable: false,
      };

    case 'TOKEN_INVALID':
    case 'TOKEN_REVOKED':
    case 'UNAUTHORIZED':
      return {
        code,
        title: '登录凭证已失效或被吊销（401）',
        detail: baseMessage,
        suggestion: '当前个人 SSO 凭证已过期或已被管理员吊销，请重新完成企业 SSO 登录。',
        retryable: false,
      };

    case 'PARSER_UNAVAILABLE':
    case 'AUTHZ_UNAVAILABLE':
    case 'QUOTA_UNAVAILABLE':
      return {
        code,
        title: '平台依赖服务暂不可用（503）',
        detail: baseMessage,
        suggestion: '网关安全解析、权限中心或配额服务正在短暂抖动，请稍后重试；若持续出现请联系平台值班管理员。',
        retryable: true,
      };

    case 'CANCELLED':
      return {
        code,
        title: '查询已取消',
        detail: baseMessage,
        suggestion: '本次执行已中止并释放网关并发占位，可直接修改 SQL 后重新执行。',
        retryable: false,
      };

    default:
      return {
        code,
        title: `查询执行失败（${code}）`,
        detail: baseMessage,
        suggestion: '请检查 SQL 语法、表名与字段名是否正确，或点击「方言提示」确认目标引擎限制。',
        retryable: false,
      };
  }
}
