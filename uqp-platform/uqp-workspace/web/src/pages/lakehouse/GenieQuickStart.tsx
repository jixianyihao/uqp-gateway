import type { GenieSpaceItem } from '../../api/lakehouseApi';
import { Button, Combobox } from '../../components';
import { Icon } from '../../icons/Icon';
import { starterCards } from './genieThread';
import './genieQuickStart.css';

interface Props {
  spaces: GenieSpaceItem[];
  space: GenieSpaceItem;
  onSelect: (id: string) => void;
  draft: string;
  onDraft: (text: string) => void;
  onAsk: (question: string) => void;
}

export function GenieQuickStart({ spaces, space, onSelect, draft, onDraft, onAsk }: Props) {
  const questions = starterCards(space.tables, space.sampleQuestions ?? []);
  const hint = questions[0]?.question;
  return (
    <section className="genie-quick" aria-label="开始问数">
      <div className="genie-quick__box">
        <div className="genie-quick__row">
          <Combobox
            ariaLabel="选择问数空间"
            icon="database"
            className="genie-quick__space"
            value={space.id}
            onChange={onSelect}
            options={spaces.map(s => ({
              value: s.id, label: s.name,
              description: [s.domain, s.owner, s.engine, `${s.tables.length} 张表`].filter(Boolean).join(' · '),
            }))}
            searchPlaceholder="搜索问数空间、领域或负责人"
            emptyText="没有匹配的问数空间"
          />
          <span className="genie-quick__access">
            <Icon name="shield-check" /> 只读查询 · 按你的表权限执行
          </span>
        </div>
        <textarea
          aria-label="直接提问"
          rows={2}
          maxLength={2000}
          placeholder={hint ? `想分析什么？例如，${hint}` : '输入你想分析的问题'}
          value={draft}
          onChange={e => onDraft(e.target.value)}
          onKeyDown={e => {
            if (e.key !== 'Enter' || e.shiftKey || e.nativeEvent.isComposing || e.keyCode === 229) return;
            e.preventDefault();
            if (draft.trim()) onAsk(draft.trim());
          }}
        />
        <div className="genie-quick__row">
          <span>Enter 发送 · Shift + Enter 换行</span>
          <Button variant="primary" icon="send" disabled={!draft.trim()} onClick={() => onAsk(draft.trim())}>
            开始分析
          </Button>
        </div>
      </div>
      {questions.length > 0 && (
        <div className="genie-quick__questions" role="group" aria-label="问数空间常用问题">
          <h2>问数空间常用问题</h2>
          {questions.map(({ question }) => (
            <button type="button" key={question} onClick={() => onAsk(question)}>{question}</button>
          ))}
        </div>
      )}
    </section>
  );
}
