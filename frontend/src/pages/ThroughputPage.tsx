/**
 * WIKI4AI-247: the throughput page (`/throughput`) — a table per day.
 *
 * Every number on this page is a field of `ProjectThroughputResponseDTO`, which
 * `ProjectThroughputService` derives from `work_item_events` and
 * `work_item_changes`. The page adds no arithmetic of its own: no median, no sum,
 * no share. The only rendering decision is formatting (seconds → "2h 05m") and
 * the `actorId = null` row labelled "no actor" — the same unattributed shape the
 * metrics page of WIKI4AI-164 renders.
 *
 * The window is one day by default because the card's acceptance is a daily
 * report: `from=<day>&to=<day>` is the one call the director sends the owner.
 */
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useProjectThroughput } from '../hooks/useThroughput';
import { formatDurationSeconds } from './coordinationModel';
import './ThroughputPage.css';

function todayIso(): string {
  return new Date().toISOString().slice(0, 10);
}

/** A row is labelled by the actor the API named; null is a REAL row, not id 0. */
function rowKey(actorId: number | null): string {
  return actorId === null ? 'unattributed' : String(actorId);
}

function ThroughputIcon() {
  return (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <polyline points="3 17 9 11 13 15 21 7" />
      <polyline points="15 7 21 7 21 13" />
    </svg>
  );
}

export default function ThroughputPage() {
  const { t } = useTranslation();
  const [projectId, setProjectId] = useState('');
  const [day, setDay] = useState(todayIso());

  const idNumber = Number(projectId);
  const valid = projectId !== '' && Number.isFinite(idNumber) && idNumber > 0;

  const { throughput, isLoading, isError } = useProjectThroughput(
    valid ? idNumber : null,
    day ? { from: day, to: day } : {},
  );

  const duration = (seconds: number | null): string =>
    formatDurationSeconds(seconds, t) ?? '—';

  return (
    <div className="throughput-page" data-testid="throughput-page">
      <header className="throughput-header">
        <h1><ThroughputIcon /> {t('throughput.title')}</h1>
        <p className="throughput-subtitle">{t('throughput.subtitle')}</p>
      </header>

      <form
        className="throughput-controls"
        onSubmit={(e) => e.preventDefault()}
        aria-label={t('throughput.title')}
      >
        <label>
          {t('throughput.projectId')}
          <input
            type="number"
            min="1"
            value={projectId}
            onChange={(e) => setProjectId(e.target.value)}
            data-testid="throughput-project-id"
          />
        </label>
        <label>
          {t('throughput.day')}
          <input
            type="date"
            value={day}
            onChange={(e) => setDay(e.target.value)}
            data-testid="throughput-day"
          />
        </label>
      </form>

      {!valid && <p className="throughput-hint">{t('throughput.pickProject')}</p>}
      {valid && isLoading && <p className="throughput-hint">{t('app.loading')}</p>}
      {valid && isError && <p className="throughput-error">{t('throughput.loadError')}</p>}

      {valid && throughput && (
        <>
          <p className="throughput-window" data-testid="throughput-window">
            {t('throughput.window', { from: throughput.from ?? '—', to: throughput.to ?? '—' })}
          </p>
          <table className="throughput-table" data-testid="throughput-table">
            <thead>
              <tr>
                <th>{t('throughput.actor')}</th>
                <th>{t('throughput.closedItems')}</th>
                <th>{t('throughput.mergedMrs')}</th>
                <th>{t('throughput.claimToDone')}</th>
                <th>{t('throughput.active')}</th>
                <th>{t('throughput.idle')}</th>
                <th>{t('throughput.offline')}</th>
              </tr>
            </thead>
            <tbody>
              {throughput.rows.map((row) => (
                <tr key={rowKey(row.actorId)} data-testid={`throughput-row-${rowKey(row.actorId)}`}>
                  <td>{row.actorHandle ?? t('throughput.noActor')}</td>
                  <td>{row.closedItems}</td>
                  <td>{row.mergedMrs}</td>
                  <td>
                    {row.claimToDoneMedianSeconds === null
                      ? '—'
                      : `${duration(row.claimToDoneMedianSeconds)} (${row.claimToDoneReliableSamples})`}
                  </td>
                  <td>{duration(row.activeSeconds)}</td>
                  <td>{duration(row.idleSeconds)}</td>
                  <td>{duration(row.offlineSeconds)}</td>
                </tr>
              ))}
              {throughput.rows.length === 0 && (
                <tr>
                  <td colSpan={7}>{t('throughput.empty')}</td>
                </tr>
              )}
            </tbody>
            {throughput.totals && (
              <tfoot>
                <tr data-testid="throughput-totals">
                  <td>{t('throughput.totals')}</td>
                  <td>{throughput.totals.closedItems}</td>
                  <td>{throughput.totals.mergedMrs}</td>
                  <td>
                    {throughput.totals.claimToDoneMedianSeconds === null
                      ? '—'
                      : `${duration(throughput.totals.claimToDoneMedianSeconds)} (${throughput.totals.claimToDoneReliableSamples})`}
                  </td>
                  <td />
                  <td>{duration(throughput.totals.idleSeconds)}</td>
                  <td>{duration(throughput.totals.offlineSeconds)}</td>
                </tr>
              </tfoot>
            )}
          </table>
        </>
      )}
    </div>
  );
}
