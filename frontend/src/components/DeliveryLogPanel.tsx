/**
 * WIKI4AI-225 MR3: the delivery log of one agent, read-only.
 *
 * Shows the existing `wake_deliveries` rows (channel, state, UTC time, failure
 * reason) plus the configuration state, which the card demands be readable in
 * the UI and not only in the log: "channel not configured" and "channel …
 * disabled" are rendered as text, so a switched-off delivery is visible before
 * anything is delivered — no silent half-on.
 *
 * Accessibility (the card's rule):
 * - one focusable element per action: the single toggle button; the expanded
 *   panel is a plain list with no nested interactive elements (the `!116`
 *   anti-pattern is not repeated here);
 * - every state is text — the outcome label is always a word, color is never
 *   the only trace (`data-outcome` exists for styling, the label for humans);
 * - `aria-live="polite"` announces config state and loading, `role="alert"`
 *   the failure to read.
 *
 * Unknown outcome words survive verbatim — the same invariant `DeliveryStatus`
 * keeps on the backend (WIKI4AI-231's rule for external words): a word outside
 * the five-word vocabulary is rendered as-is, never dropped, never coerced.
 */
import { useCallback, useState } from 'react';
import { useTranslation } from 'react-i18next';
import {
  readWakeConfig,
  readWakeLog,
  type WakeConfigState,
  type WakeDeliveryView,
} from '../services/deliveryApi';

/** The closed `wake_deliveries.outcome` vocabulary (V33 CHECK). */
const KNOWN_OUTCOMES = ['sent', 'coalesced', 'busy', 'failed', 'skipped'] as const;

export default function DeliveryLogPanel({ handle }: { handle: string }) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const [loading, setLoading] = useState(false);
  const [readFailed, setReadFailed] = useState(false);
  const [config, setConfig] = useState<WakeConfigState | null>(null);
  const [rows, setRows] = useState<WakeDeliveryView[] | null>(null);

  const toggle = useCallback(() => {
    const next = !open;
    setOpen(next);
    if (next && rows === null && !loading) {
      setLoading(true);
      setReadFailed(false);
      void Promise.all([readWakeConfig(handle), readWakeLog(handle)])
        .then(([configState, log]) => {
          setConfig(configState);
          setRows(log);
        })
        .catch(() => setReadFailed(true))
        .finally(() => setLoading(false));
    }
  }, [open, rows, loading, handle]);

  const outcomeLabel = useCallback(
    (outcome: string): string => {
      const word = outcome.toLowerCase();
      if ((KNOWN_OUTCOMES as readonly string[]).includes(word)) {
        return t(`agents.delivery.outcome.${word}`);
      }
      return outcome;
    },
    [t],
  );

  const configText = useCallback(
    (state: WakeConfigState): string => {
      if (state.kind === 'not-configured') return t('agents.delivery.notConfigured');
      if (state.kind === 'unavailable') return t('agents.delivery.configUnavailable');
      return state.config.enabled
        ? t('agents.delivery.enabled', { channel: state.config.adapterType })
        : t('agents.delivery.disabled', { channel: state.config.adapterType });
    },
    [t],
  );

  return (
    <div className="delivery-panel" data-testid={`delivery-panel-${handle}`}>
      <button
        type="button"
        className="btn btn-small"
        data-testid={`delivery-toggle-${handle}`}
        aria-expanded={open}
        aria-controls={`delivery-body-${handle}`}
        onClick={toggle}
      >
        {t('agents.delivery.open')}
      </button>

      {open && (
        <div id={`delivery-body-${handle}`} className="delivery-body">
          <p
            className="delivery-config"
            role="status"
            aria-live="polite"
            data-testid={`delivery-config-${handle}`}
          >
            {loading
              ? t('agents.delivery.loading')
              : config !== null
                ? configText(config)
                : readFailed
                  ? t('agents.delivery.readFailed')
                  : ''}
          </p>

          {readFailed && (
            <p className="delivery-error" role="alert" data-testid={`delivery-error-${handle}`}>
              {t('agents.delivery.readFailed')}
            </p>
          )}

          {!loading && !readFailed && rows !== null && rows.length === 0 && (
            <p className="delivery-empty" data-testid={`delivery-empty-${handle}`}>
              {t('agents.delivery.empty')}
            </p>
          )}

          {!loading && !readFailed && rows !== null && rows.length > 0 && (
            <ul className="delivery-list" data-testid={`delivery-log-${handle}`}>
              {rows.map((row) => (
                <li key={row.id} className="delivery-row" data-testid={`delivery-row-${row.id}`}>
                  <span className="delivery-channel" data-testid={`delivery-channel-${row.id}`}>
                    {row.adapterType}
                  </span>
                  <span
                    className="delivery-outcome"
                    data-outcome={row.outcome.toLowerCase()}
                    data-testid={`delivery-outcome-${row.id}`}
                  >
                    {outcomeLabel(row.outcome)}
                  </span>
                  <span className="delivery-time" data-testid={`delivery-time-${row.id}`}>
                    {row.createdAtUtc ?? t('agents.delivery.timeMissing')}
                  </span>
                  {row.detail !== null && (
                    <span className="delivery-detail" data-testid={`delivery-detail-${row.id}`}>
                      {row.detail}
                    </span>
                  )}
                </li>
              ))}
            </ul>
          )}
        </div>
      )}
    </div>
  );
}
