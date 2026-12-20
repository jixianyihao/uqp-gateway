import React, { useEffect, useState } from 'react';
import { engineeringApi } from '../../api/lakehouse/engineering';
import { Alert, Button, Modal, Spinner, Tabs, toast } from '../../components';
import { copyText } from '../../lib/format';
import { safeErrMsg } from '../../pages/lakehouse/shared';

interface Props {
  jobId: string;
  jobName: string;
  onClose: () => void;
}

export const JobCodeModal: React.FC<Props> = ({ jobId, jobName, onClose }) => {
  const [format, setFormat] = useState<'yaml' | 'json' | 'airflow'>('yaml');
  const [code, setCode] = useState('');
  const [filename, setFilename] = useState('');
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    let cancelled = false;
    setLoading(true);
    setError(null);
    void engineeringApi
      .exportJobCode(jobId, format)
      .then((res) => {
        if (!cancelled) {
          setCode(res.code);
          setFilename(res.filename);
        }
      })
      .catch((err) => {
        if (!cancelled) setError(safeErrMsg(err));
      })
      .finally(() => {
        if (!cancelled) setLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [jobId, format]);

  const downloadFile = () => {
    if (!code) return;
    const blob = new Blob([code], { type: 'text/plain;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = filename || `${jobId}.${format === 'airflow' ? 'py' : format}`;
    a.click();
    URL.revokeObjectURL(url);
  };

  return (
    <Modal
      open
      onClose={onClose}
      title={`查看与导出作业代码 · ${jobName}`}
      width={780}
      footer={
        <div className="row" style={{ width: '100%', justifyContent: 'space-between' }}>
          <span className="db-explorer__hint">
            导出定义不含任何个人 Token 或数据库凭据，可直接纳入企业 Git / Asset Bundle 版本管理。
          </span>
          <div className="row gap-2">
            <Button
              icon="copy"
              disabled={!code}
              onClick={async () => {
                if (await copyText(code)) toast.success('已复制代码', filename);
              }}
            >
              复制代码
            </Button>
            <Button icon="download" disabled={!code} onClick={downloadFile}>
              下载 {filename || '文件'}
            </Button>
            <Button variant="primary" onClick={onClose}>
              关闭
            </Button>
          </div>
        </div>
      }
    >
      <div className="db-form-stack" style={{ gap: 12 }}>
        <Tabs
          tabs={[
            { id: 'yaml', label: '声明式 YAML' },
            { id: 'json', label: 'JSON 定义' },
            { id: 'airflow', label: 'Airflow 3.4.1 Python DAG' },
          ]}
          value={format}
          onChange={(v) => setFormat(v as 'yaml' | 'json' | 'airflow')}
          ariaLabel="导出代码格式"
        />
        {loading ? (
          <div style={{ padding: 36, textAlign: 'center' }}>
            <Spinner size={22} label="正在生成代码…" />
          </div>
        ) : error ? (
          <Alert tone="error" title="导出失败">{error}</Alert>
        ) : (
          <pre
            className="db-sqlblock"
            style={{ margin: 0, maxHeight: 420, overflow: 'auto', fontSize: 12, lineHeight: 1.5 }}
          >
            <code>{code}</code>
          </pre>
        )}
      </div>
    </Modal>
  );
};
