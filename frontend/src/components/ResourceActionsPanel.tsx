/**
 * WIKI4AI-260: the actions half of one resource card on `/resources`.
 *
 * Two things live here and they must not be confused — the backend keeps them in
 * separate services for the same reason:
 *
 * 1. the DECLARATION (admin-only): what should run when the window opens and when it
 *    closes. PUT replaces BOTH edges at once, so the editor always sends both keys —
 *    a direction set to "no action" is sent as null and REMOVED, never left alone.
 *    Wiki only publishes a command; the adapter on the host runs only commands its
 *    own allowlist names there — the UI says so in the hint, because a string in the
 *    database is not a command a host obeys.
 * 2. the REPORT (read-only, every viewer): what an adapter said it actually did with
 *    one boundary (`GET /resources/{key}/action-results`). The `at` column is the
 *    BOUNDARY, not the send time — it is the identity the adapter dedups on, which
 *    is why one boundary can legitimately appear twice (ok, then skipped_duplicate).
 *
 * Client-side validation mirrors the backend's, so an obvious typo never leaves the
 * browser: MAC = six hex octets separated by colons (the backend's own regex),
 * command = host + cmd both non-empty, webhook = an http(s) URL. Anything subtler
 * (an unknown kind, an extra payload key) is the backend's 400 with the field named,
 * and that message is shown verbatim.
 */
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useSetActionsMutation } from '../hooks/useResources';
import type { ResourceActionsDTO, ResourceActionResultDTO } from '../services/boardApi';
import { formatApiDateTime } from '../pages/coordinationModel';

/** The backend's MAC pattern (ResourceActionService.MAC) — mirrored, not re-invented. */
const MAC_RE = /^([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}$/;

const ACTION_KINDS = ['', 'wol', 'command', 'webhook'] as const;

const RESULT_STATUS_KEYS: Record<string, string> = {
  ok: 'resources.resultOk',
  failed: 'resources.resultFailed',
  skipped_allowlist: 'resources.resultSkippedAllowlist',
  skipped_duplicate: 'resources.resultSkippedDuplicate',
};

interface EdgeForm {
  kind: string;
  mac: string;
  host: string;
  cmd: string;
  url: string;
}

const emptyEdge: EdgeForm = { kind: '', mac: '', host: '', cmd: '', url: '' };

function edgeFromAction(action: ResourceActionsDTO['onStart']): EdgeForm {
  if (!action) return { ...emptyEdge };
  const payload = action.payload ?? {};
  return {
    kind: action.kind ?? '',
    mac: typeof payload.mac === 'string' ? payload.mac : '',
    host: typeof payload.host === 'string' ? payload.host : '',
    cmd: typeof payload.cmd === 'string' ? payload.cmd : '',
    url: typeof payload.url === 'string' ? payload.url : '',
  };
}

interface Props {
  resourceKey: string;
  /** null = the actions read failed; the panel says so instead of claiming "nothing declared". */
  actions: ResourceActionsDTO | null;
  /** null = the results read failed. */
  results: ResourceActionResultDTO[] | null;
  isAdmin: boolean;
  language: string;
}

/**
 * The editor is a separate component mounted with a `key` derived from the server's
 * declaration: state initializes from the actions it was mounted with, and when the
 * declaration changes (a save, another writer) the identity changes and React
 * remounts it onto the fresh values. No effect copying props into state.
 */
function ActionsEditor({ resourceKey, actions }: { resourceKey: string; actions: ResourceActionsDTO }) {
  const { t } = useTranslation();
  const setActions = useSetActionsMutation();
  const [startForm, setStartForm] = useState<EdgeForm>(() => edgeFromAction(actions.onStart));
  const [stopForm, setStopForm] = useState<EdgeForm>(() => edgeFromAction(actions.onStop));
  const [localError, setLocalError] = useState<string | null>(null);

  const edgeError = (edge: EdgeForm): string | null => {
    if (!edge.kind) return null;
    if (edge.kind === 'wol' && !MAC_RE.test(edge.mac)) return t('resources.invalidMac');
    if (edge.kind === 'command' && (!edge.host.trim() || !edge.cmd.trim()))
      return t('resources.invalidCommand');
    if (edge.kind === 'webhook' && !/^https?:\/\//.test(edge.url.trim()))
      return t('resources.invalidUrl');
    return null;
  };

  const payloadOf = (edge: EdgeForm): Record<string, unknown> => {
    if (edge.kind === 'wol') return { mac: edge.mac };
    if (edge.kind === 'command') return { host: edge.host.trim(), cmd: edge.cmd.trim() };
    if (edge.kind === 'webhook') return { url: edge.url.trim() };
    return {};
  };

  const save = () => {
    const problem = edgeError(startForm) ?? edgeError(stopForm);
    setLocalError(problem);
    if (problem) return; // the obvious typo never reaches the server
    setActions
      .mutateAsync({
        key: resourceKey,
        onStart: startForm.kind ? { kind: startForm.kind, payload: payloadOf(startForm) } : null,
        onStop: stopForm.kind ? { kind: stopForm.kind, payload: payloadOf(stopForm) } : null,
      })
      .catch(() => undefined); // a subtler 400 names its field; shown below
  };

  const renderEdge = (
    label: string,
    edge: EdgeForm,
    setEdge: (next: EdgeForm) => void,
    testid: string,
  ) => (
    <div className="resource-action-edge" data-testid={testid}>
      <span className="resource-action-edge-label">{label}</span>
      <select
        value={edge.kind}
        onChange={(e) => setEdge({ ...edge, kind: e.target.value })}
        data-testid={`${testid}-kind`}
      >
        {ACTION_KINDS.map((kind) => (
          <option key={kind || 'none'} value={kind}>
            {kind === '' ? t('resources.actionNone') : t(`resources.actionKind${kind}`)}
          </option>
        ))}
      </select>
      {edge.kind === 'wol' ? (
        <label>
          MAC
          <input
            value={edge.mac}
            placeholder="AA:BB:CC:DD:EE:FF"
            onChange={(e) => setEdge({ ...edge, mac: e.target.value })}
            data-testid={`${testid}-mac`}
          />
        </label>
      ) : null}
      {edge.kind === 'command' ? (
        <>
          <label>
            {t('resources.fieldHost')}
            <input
              value={edge.host}
              onChange={(e) => setEdge({ ...edge, host: e.target.value })}
              data-testid={`${testid}-host`}
            />
          </label>
          <label>
            {t('resources.fieldCmd')}
            <input
              value={edge.cmd}
              onChange={(e) => setEdge({ ...edge, cmd: e.target.value })}
              data-testid={`${testid}-cmd`}
            />
          </label>
        </>
      ) : null}
      {edge.kind === 'webhook' ? (
        <label>
          URL
          <input
            value={edge.url}
            placeholder="https://…"
            onChange={(e) => setEdge({ ...edge, url: e.target.value })}
            data-testid={`${testid}-url`}
          />
        </label>
      ) : null}
    </div>
  );

  return (
    <div className="resource-actions-editor">
      {renderEdge(t('resources.edgeStart'), startForm, setStartForm, `action-start-${resourceKey}`)}
      {renderEdge(t('resources.edgeStop'), stopForm, setStopForm, `action-stop-${resourceKey}`)}
      <p className="resource-actions-hint">{t('resources.actionsHint')}</p>
      <button
        type="button"
        onClick={save}
        disabled={setActions.isPending}
        data-testid={`actions-save-${resourceKey}`}
      >
        {t('resources.actionsSave')}
      </button>
      {localError ? (
        <p className="resources-error" data-testid={`actions-local-error-${resourceKey}`}>
          {localError}
        </p>
      ) : null}
      {setActions.error ? (
        <p className="resources-error" data-testid={`actions-error-server-${resourceKey}`}>
          {(setActions.error as Error).message}
        </p>
      ) : null}
    </div>
  );
}

export default function ResourceActionsPanel({ resourceKey, actions, results, isAdmin, language }: Props) {
  const { t } = useTranslation();

  // Identity of the server's declaration: stable while nothing writes, so the owner's
  // in-progress edit survives the 10s refetches; it changes exactly when the
  // declaration changed, which is when re-syncing is the honest thing to do.
  const serverActionsId = actions
    ? JSON.stringify([actions.onStart?.kind, actions.onStart?.payload, actions.onStop?.kind, actions.onStop?.payload])
    : 'none';

  return (
    <div className="resource-actions" data-testid={`actions-panel-${resourceKey}`}>
      <h3 className="resource-panel-heading">{t('resources.actionsHeading')}</h3>

      {actions === null ? (
        <p className="resources-error" data-testid={`actions-error-${resourceKey}`}>
          {t('resources.actionsError')}
        </p>
      ) : isAdmin ? (
        <ActionsEditor key={serverActionsId} resourceKey={resourceKey} actions={actions} />
      ) : (
        <p className="resource-actions-readonly">
          {actions.onStart || actions.onStop ? t('resources.actionsDeclared') : t('resources.actionsNone')}
        </p>
      )}

      <h3 className="resource-panel-heading">{t('resources.resultsHeading')}</h3>
      {results === null ? (
        <p className="resources-error" data-testid={`results-error-${resourceKey}`}>
          {t('resources.resultsError')}
        </p>
      ) : results.length === 0 ? (
        <p className="resource-results-empty" data-testid={`results-empty-${resourceKey}`}>
          {t('resources.resultsEmpty')}
        </p>
      ) : (
        <table className="resource-results-table" data-testid={`results-table-${resourceKey}`}>
          <thead>
            <tr>
              <th>{t('resources.colBoundary')}</th>
              <th>{t('resources.colEdge')}</th>
              <th>{t('resources.colActionKind')}</th>
              <th>{t('resources.colResultStatus')}</th>
              <th>{t('resources.colAdapter')}</th>
            </tr>
          </thead>
          <tbody>
            {results.map((row) => {
              const statusKey = RESULT_STATUS_KEYS[row.status];
              return (
                <tr key={row.id} data-testid={`result-row-${row.id}`}>
                  <td>{formatApiDateTime(row.at, language)}</td>
                  <td>{row.action === 'on_start' ? t('resources.edgeStart') : t('resources.edgeStop')}</td>
                  <td>{row.kind}</td>
                  <td className={`result-status status-${row.status}`} title={row.detail ?? undefined}>
                    {statusKey ? t(statusKey) : row.status}
                  </td>
                  <td>{row.adapter ?? ''}</td>
                </tr>
              );
            })}
          </tbody>
        </table>
      )}
    </div>
  );
}
