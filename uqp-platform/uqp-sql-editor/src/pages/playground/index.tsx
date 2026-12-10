import React, { useEffect, useMemo, useRef, useState } from 'react';
import {
  Button,
  Checkbox,
  Dropdown,
  Field,
  IconButton,
  Input,
  Menu,
  MenuItem,
  Modal,
  Select,
  Textarea,
  toast,
} from '../../components';
import { Icon } from '../../icons/Icon';
import { copyText } from '../../lib/format';
import {
  CODE_LANGUAGES,
  PLAYGROUND_EXAMPLES,
  PLAYGROUND_MODELS,
  PROTOTYPE_PROMPT,
  PROTOTYPE_TOOL,
  TOOL_CATALOG,
  buildCodeSnippet,
  modelName,
  usePlaygroundStore,
  type CodeLanguage,
} from './store';
import '../../styles/pages-playground.css';

/**
 * Playground（`/ml/playground`）。
 *
 * 结构按 `.refs/playground.md` 对齐：标题栏（大标题 + `Provide feedback`）、工具行
 * （`Configure endpoint` / 模型选择 / `Tools` / `Get code` / `Clear History` /
 * `Remove this endpoint` / `Add endpoint`）、中间可滚动的主体
 * （`Prototype an Agent` 与 `Start with an example` 两张卡片，对话开始后换成会话记录）、
 * 底部 `Add system prompt` + 输入框 + 许可说明页脚。
 *
 * 助手回复是本地 mock 规则生成的流式文本，不发任何网络请求。
 */
export const PlaygroundPage: React.FC = () => {
  const endpoints = usePlaygroundStore((state) => state.endpoints);
  const activeEndpointId = usePlaygroundStore((state) => state.activeEndpointId);
  const model = usePlaygroundStore((state) => state.model);
  const tools = usePlaygroundStore((state) => state.tools);
  const customTools = usePlaygroundStore((state) => state.customTools);
  const messages = usePlaygroundStore((state) => state.messages);
  const draft = usePlaygroundStore((state) => state.draft);
  const systemPrompt = usePlaygroundStore((state) => state.systemPrompt);
  const systemPromptOpen = usePlaygroundStore((state) => state.systemPromptOpen);
  const streamingId = usePlaygroundStore((state) => state.streamingId);
  const pendingReply = usePlaygroundStore((state) => state.pendingReply);

  const setDraft = usePlaygroundStore((state) => state.setDraft);
  const setModel = usePlaygroundStore((state) => state.setModel);
  const toggleTool = usePlaygroundStore((state) => state.toggleTool);
  const addCustomTool = usePlaygroundStore((state) => state.addCustomTool);
  const addEndpoint = usePlaygroundStore((state) => state.addEndpoint);
  const removeEndpoint = usePlaygroundStore((state) => state.removeEndpoint);
  const clearHistory = usePlaygroundStore((state) => state.clearHistory);
  const send = usePlaygroundStore((state) => state.send);
  const setSystemPrompt = usePlaygroundStore((state) => state.setSystemPrompt);
  const toggleSystemPrompt = usePlaygroundStore((state) => state.toggleSystemPrompt);

  const [toolsOpen, setToolsOpen] = useState(false);
  const [endpointOpen, setEndpointOpen] = useState(false);
  const [addEndpointOpen, setAddEndpointOpen] = useState(false);
  const [createToolOpen, setCreateToolOpen] = useState(false);
  const [codeOpen, setCodeOpen] = useState(false);
  const [codeLanguage, setCodeLanguage] = useState<CodeLanguage>('python');
  const [newEndpointName, setNewEndpointName] = useState('');
  const [newEndpointModel, setNewEndpointModel] = useState(model);
  const [newToolName, setNewToolName] = useState('');
  const [newToolDescription, setNewToolDescription] = useState('');

  const promptRef = useRef<HTMLTextAreaElement | null>(null);

  const activeEndpoint = useMemo(
    () => endpoints.find((endpoint) => endpoint.id === activeEndpointId) ?? endpoints[0],
    [endpoints, activeEndpointId],
  );

  const allTools = useMemo(() => [...TOOL_CATALOG, ...customTools], [customTools]);

  /* 流式输出：按时间把待回复文本分片追加到助手消息上。 */
  useEffect(() => {
    if (!streamingId || !pendingReply) return;
    const timer = window.setInterval(() => {
      const state = usePlaygroundStore.getState();
      const message = state.messages.find((item) => item.id === state.streamingId);
      if (!message || !state.pendingReply) {
        window.clearInterval(timer);
        return;
      }
      if (message.content.length >= state.pendingReply.length) {
        state.finishStream();
        window.clearInterval(timer);
        return;
      }
      state.appendStream(state.pendingReply.slice(message.content.length, message.content.length + 4));
    }, 16);
    return () => window.clearInterval(timer);
  }, [streamingId, pendingReply]);

  const tryPrompt = (prompt: string) => {
    setDraft(prompt);
    window.setTimeout(() => promptRef.current?.focus(), 0);
  };

  const copySnippet = async (text: string) => {
    const ok = await copyText(text);
    if (ok) toast.success('Copied to clipboard');
    else toast.error('Copy failed', 'The clipboard is not available in this browser.');
  };

  const codeSnippet = useMemo(
    () =>
      buildCodeSnippet(
        codeLanguage,
        activeEndpoint?.name ?? 'databricks-gpt-oss-120b',
        tools,
        systemPrompt,
      ),
    [codeLanguage, activeEndpoint, tools, systemPrompt],
  );

  const submitNewEndpoint = () => {
    const name = newEndpointName.trim() || `databricks-${newEndpointModel.replace(/^databricks-/, '')}`;
    addEndpoint(name, newEndpointModel);
    setAddEndpointOpen(false);
    setNewEndpointName('');
    toast.success('Endpoint added', name);
  };

  const submitNewTool = () => {
    const name = newToolName.trim();
    if (!name) return;
    const id = name.includes('.') ? name : `my_tools.${name.replace(/\s+/g, '_').toLowerCase()}`;
    addCustomTool({ id, title: name, description: newToolDescription.trim() || 'Custom tool' });
    setCreateToolOpen(false);
    setNewToolName('');
    setNewToolDescription('');
    toast.success('Tool added', id);
  };

  const hasHistory = messages.length > 0;

  return (
    <div className="db-playground">
      <header className="db-playground__header">
        <div className="db-playground__titlerow">
          <h1 className="db-playground__title">Playground</h1>
          <a
            className="db-playground__feedback"
            href="#"
            onClick={(event) => {
              event.preventDefault();
              toast.info('Provide feedback', 'This replica does not open the feedback form.');
            }}
          >
            Provide feedback
            <Icon name="external-link" size={11} />
          </a>
        </div>
      </header>

      <div className="db-playground__toolbar">
        <button
          type="button"
          className="db-playground__iconbtn"
          aria-label="Configure endpoint"
          aria-haspopup="dialog"
          aria-expanded={endpointOpen}
          onClick={() => setEndpointOpen(true)}
        >
          <Icon name="settings" size={16} />
        </button>

        <div className="db-playground__toolbar-right">
          <Dropdown
            align="start"
            trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
              <button
                type="button"
                className="db-playground__toolbtn"
                data-testid="genai.playground.model-menu-v2-trigger"
                aria-label={`Model: ${modelName(model)}`}
                aria-haspopup={haspopup}
                aria-expanded={expanded}
              >
                <span>{modelName(model)}</span>
                <Icon name="chevron-down" />
              </button>
            )}
          >
            <Menu>
              {PLAYGROUND_MODELS.map((item) => (
                <MenuItem
                  key={item.id}
                  checkable
                  checked={item.id === model}
                  label={item.name}
                  onSelect={() => setModel(item.id)}
                />
              ))}
            </Menu>
          </Dropdown>

          <button
            type="button"
            className="db-playground__toolbtn"
            aria-label="Tools"
            aria-haspopup="dialog"
            aria-expanded={toolsOpen}
            onClick={() => setToolsOpen(true)}
          >
            <span>Tools</span>
            <Icon name="chevron-down" />
          </button>

          <Dropdown
            align="start"
            trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
              <button
                type="button"
                className="db-playground__toolbtn db-playground__toolbtn--bordered"
                aria-haspopup={haspopup}
                aria-expanded={expanded}
              >
                <span>Get code</span>
                <Icon name="chevron-down" />
              </button>
            )}
          >
            <Menu>
              {CODE_LANGUAGES.map((language) => (
                <MenuItem
                  key={language.id}
                  label={language.label}
                  onSelect={() => {
                    setCodeLanguage(language.id);
                    setCodeOpen(true);
                  }}
                />
              ))}
            </Menu>
          </Dropdown>

          <span className="db-playground__toolbar-gap" />

          <IconButton
            icon="history"
            label="Clear History"
            disabled={!hasHistory}
            onClick={() => {
              clearHistory();
              toast.info('History cleared');
            }}
          />
          <IconButton
            icon="trash"
            label="Remove this endpoint"
            disabled={endpoints.length <= 1}
            onClick={() => {
              const removed = activeEndpoint?.name;
              removeEndpoint();
              toast.info('Endpoint removed', removed);
            }}
          />
          <IconButton
            icon="plus"
            label="Add endpoint"
            onClick={() => {
              setNewEndpointModel(model);
              setNewEndpointName('');
              setAddEndpointOpen(true);
            }}
          />
        </div>
      </div>

      <div className="db-playground__body">
        {hasHistory ? (
          <div className="db-playground__thread" aria-label="Conversation">
            {messages.map((message) => {
              const streaming = message.id === streamingId;
              return (
                <article
                  key={message.id}
                  className={`db-playground-msg db-playground-msg--${message.role}`}
                  aria-live={streaming ? 'polite' : undefined}
                >
                  <div className="db-playground-msg__role">
                    {message.role === 'user' ? 'You' : modelName(model)}
                  </div>
                  <div className="db-playground-msg__body">
                    {message.content}
                    {streaming && message.content.length === 0 ? (
                      <span className="db-playground-msg__dots" aria-label="Generating">
                        <i />
                        <i />
                        <i />
                      </span>
                    ) : null}
                  </div>
                </article>
              );
            })}
          </div>
        ) : (
          <div className="db-playground__cards">
            <section className="db-playground-card" aria-label="Prototype an Agent">
              <h2 className="db-playground-card__title">Prototype an Agent</h2>

              <div className="db-playground-card__row">
                <span className="db-playground-card__icon">
                  <Icon name="sliders" size={16} />
                </span>
                <div className="db-playground-card__text">
                  <div className="db-playground-card__headline">
                    Add a pre-built tool from the catalog <strong>system.ai</strong>
                  </div>
                  <div className="db-playground-card__sub">
                    Ready to use tools provided by Databricks.{' '}
                    <a
                      href="#"
                      onClick={(event) => {
                        event.preventDefault();
                        toast.info('Tool catalog', 'This replica does not link to external documentation.');
                      }}
                    >
                      Learn more
                    </a>
                    <Icon name="external-link" size={10} />
                  </div>
                </div>
                <Dropdown
                  align="end"
                  trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
                    <button
                      type="button"
                      className="db-playground__btn db-playground__btn--bordered"
                      aria-haspopup={haspopup}
                      aria-expanded={expanded}
                    >
                      <span>Choose</span>
                      <Icon name="chevron-down" />
                    </button>
                  )}
                >
                  <Menu>
                    {TOOL_CATALOG.map((tool) => (
                      <MenuItem
                        key={tool.id}
                        label={tool.id}
                        description={tool.description}
                        onSelect={() => toggleTool(tool.id)}
                      />
                    ))}
                  </Menu>
                </Dropdown>
              </div>

              <div className="db-playground-card__example">
                <span className="db-playground-card__quote">&quot;{PROTOTYPE_PROMPT}&quot;</span>
                <span className="db-playground-chip">{PROTOTYPE_TOOL}</span>
                <button type="button" className="db-playground-card__try" onClick={() => tryPrompt(PROTOTYPE_PROMPT)}>
                  Try
                </button>
              </div>

              <div className="db-playground-card__row">
                <span className="db-playground-card__icon">
                  <Icon name="sliders" size={16} />
                </span>
                <div className="db-playground-card__text">
                  <div className="db-playground-card__headline">Add your own tool</div>
                  <div className="db-playground-card__sub">
                    Get an agent LLM to execute a specific task using functions as tools. Learn more about Unity
                    Catalog tools.
                    <Icon name="external-link" size={10} />
                  </div>
                </div>
                <Dropdown
                  align="end"
                  trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
                    <button
                      type="button"
                      className="db-playground__linkbtn"
                      aria-haspopup={haspopup}
                      aria-expanded={expanded}
                    >
                      <span>Add</span>
                      <Icon name="chevron-down" size={12} />
                    </button>
                  )}
                >
                  <Menu>
                    <MenuItem
                      label="Function"
                      description="Wrap an existing function as a tool."
                      onSelect={() => setCreateToolOpen(true)}
                    />
                    <MenuItem
                      label="External endpoint"
                      description="Call an HTTP endpoint from the agent."
                      onSelect={() => setCreateToolOpen(true)}
                    />
                    <MenuItem
                      label="MCP server"
                      description="Expose the tools of an MCP server."
                      onSelect={() => setCreateToolOpen(true)}
                    />
                  </Menu>
                </Dropdown>
                <Button iconRight="external-link" onClick={() => setCreateToolOpen(true)}>
                  Create tool
                </Button>
              </div>
            </section>

            <section className="db-playground-card" aria-label="Start with an example">
              <h2 className="db-playground-card__title">Start with an example</h2>

              {PLAYGROUND_EXAMPLES.map((example) => (
                <div key={example.id} className="db-playground-card__row">
                  <span className="db-playground-card__icon">
                    <Icon name={example.icon} size={16} />
                  </span>
                  <div className="db-playground-card__text">
                    <div className="db-playground-card__headline">{example.title}</div>
                    <div className="db-playground-card__sub">{example.description}</div>
                  </div>
                  {example.tool ? <span className="db-playground-chip">{example.tool}</span> : null}
                  <button type="button" className="db-playground-card__try" onClick={() => tryPrompt(example.prompt)}>
                    Try
                  </button>
                </div>
              ))}
            </section>
          </div>
        )}
      </div>

      <div className="db-playground__composer">
        <div className="db-playground__sysbar">
          {systemPromptOpen ? (
            <div className="db-playground__sysrow">
              <Textarea
                aria-label="System prompt"
                placeholder="Add a system prompt"
                value={systemPrompt}
                onChange={(event) => setSystemPrompt(event.target.value)}
              />
              <button
                type="button"
                className="db-playground__iconbtn"
                aria-label="Remove system prompt"
                onClick={toggleSystemPrompt}
              >
                <Icon name="close" size={14} />
              </button>
            </div>
          ) : (
            <button type="button" className="db-playground__linkbtn" onClick={toggleSystemPrompt}>
              <Icon name="plus" size={12} />
              <span>Add system prompt</span>
            </button>
          )}
        </div>

        <div className="db-playground__inputrow">
          <textarea
            ref={promptRef}
            className="db-playground__input"
            value={draft}
            placeholder="Start typing ..."
            aria-label="Prompt Input"
            onChange={(event) => setDraft(event.target.value)}
            onKeyDown={(event) => {
              if (event.key === 'Enter' && !event.shiftKey) {
                event.preventDefault();
                send();
              }
            }}
          />
          <button
            type="button"
            className="db-playground__send"
            aria-label="Send"
            disabled={!draft.trim()}
            onClick={() => send()}
          >
            <Icon name="send" size={16} />
          </button>
        </div>

        <p className="db-playground__footer">
          Models called in Playground may be subject to license requirements and/or use policies.{' '}
          <a
            href="#"
            onClick={(event) => {
              event.preventDefault();
              toast.info('Model licenses', 'This replica does not link to external documentation.');
            }}
          >
            Learn more
          </a>
          <Icon name="external-link" size={10} />
        </p>
      </div>

      <Modal
        open={endpointOpen}
        onClose={() => setEndpointOpen(false)}
        title="Configure endpoint"
        width={520}
        footer={
          <Button variant="primary" onClick={() => setEndpointOpen(false)}>
            Save
          </Button>
        }
      >
        <div className="db-playground__modal">
          <Field label="Endpoint name">
            <Input readOnly value={activeEndpoint?.name ?? ''} aria-label="Endpoint name" />
          </Field>
          <Field label="Model">
            <Select
              aria-label="Endpoint model"
              value={model}
              options={PLAYGROUND_MODELS.map((item) => ({ value: item.id, label: item.name }))}
              onChange={(value) => setModel(value)}
            />
          </Field>
          <Field label="Enabled tools" hint="Tools can also be toggled from the Tools menu in the toolbar.">
            <div className="db-playground__toollist">
              {allTools.map((tool) => (
                <div key={tool.id} className="db-playground__toolrow">
                  <Checkbox
                    checked={tools.includes(tool.id)}
                    label={tool.id}
                    onChange={() => toggleTool(tool.id)}
                  />
                </div>
              ))}
            </div>
          </Field>
        </div>
      </Modal>

      <Modal
        open={toolsOpen}
        onClose={() => setToolsOpen(false)}
        title="Tools"
        width={520}
        footer={
          <Button variant="primary" onClick={() => setToolsOpen(false)}>
            Done
          </Button>
        }
      >
        <div className="db-playground__toollist">
          {allTools.map((tool) => (
            <div key={tool.id} className="db-playground__toolrow">
              <Checkbox checked={tools.includes(tool.id)} label={tool.id} onChange={() => toggleTool(tool.id)} />
              <span className="db-playground__tooldesc">{tool.description}</span>
            </div>
          ))}
        </div>
      </Modal>

      <Modal
        open={addEndpointOpen}
        onClose={() => setAddEndpointOpen(false)}
        title="Add endpoint"
        width={480}
        footer={
          <Button variant="primary" onClick={submitNewEndpoint}>
            Add endpoint
          </Button>
        }
      >
        <div className="db-playground__modal">
          <Field label="Endpoint name" hint="The name is used as the serving endpoint path in the code snippet.">
            <Input
              value={newEndpointName}
              placeholder="databricks-gpt-oss-120b"
              aria-label="New endpoint name"
              onChange={(event) => setNewEndpointName(event.target.value)}
            />
          </Field>
          <Field label="Model">
            <Select
              aria-label="New endpoint model"
              value={newEndpointModel}
              options={PLAYGROUND_MODELS.map((item) => ({ value: item.id, label: item.name }))}
              onChange={(value) => setNewEndpointModel(value)}
            />
          </Field>
        </div>
      </Modal>

      <Modal
        open={createToolOpen}
        onClose={() => setCreateToolOpen(false)}
        title="Create tool"
        width={480}
        footer={
          <Button variant="primary" onClick={submitNewTool} disabled={!newToolName.trim()}>
            Create tool
          </Button>
        }
      >
        <div className="db-playground__modal">
          <Field label="Name">
            <Input
              value={newToolName}
              placeholder="get_weather"
              aria-label="Tool name"
              onChange={(event) => setNewToolName(event.target.value)}
            />
          </Field>
          <Field label="Description" hint="The agent uses the description to decide when to call the tool.">
            <Textarea
              value={newToolDescription}
              placeholder="Returns the current weather for a city."
              aria-label="Tool description"
              onChange={(event) => setNewToolDescription(event.target.value)}
            />
          </Field>
        </div>
      </Modal>

      <Modal
        open={codeOpen}
        onClose={() => setCodeOpen(false)}
        title={`Get code — ${CODE_LANGUAGES.find((item) => item.id === codeLanguage)?.label ?? 'Python'}`}
        width={640}
        footer={
          <>
            <Button icon="copy" onClick={() => void copySnippet(codeSnippet)}>
              Copy
            </Button>
            <Button variant="primary" onClick={() => setCodeOpen(false)}>
              Close
            </Button>
          </>
        }
      >
        <pre className="db-playground__code">{codeSnippet}</pre>
      </Modal>
    </div>
  );
};
