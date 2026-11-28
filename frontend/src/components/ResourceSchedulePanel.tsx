/**
 * WIKI4AI-260: the schedule half of one resource card on `/resources`.
 *
 * Everything rendered here is read from `GET /resources/{key}/schedule/next` — the
 * backend's own calculator (ResourceScheduleCalculator, WIKI4AI-251 MR1). The panel
 * is a renderer, not a calculator:
 *   - the state badge shows the API's `state` verbatim (available / scheduled_off /
 *     override_on / override_off); an unknown value is rendered as-is, never hidden,
 *   - the next flips show `atLocal` — the wall-clock rendering in the RESOURCE's
 *     zone, which is what an owner reads — falling back to the raw `at` only when
 *     the API sent no local rendering,
 *   - `scheduled_off` is labelled "plánovane vypnuté": the calculator plans, it does
 *     not measure — the panel never claims the machine is actually off.
 *
 * The two editors are admin-only (the backend answers 403 to everyone else):
 *   - the window editor PUTs the whole window (days / HH:mm / HH:mm / tz) — PUT is a
 *     replacement, so the form always sends all fields it shows,
 *   - the override form POSTs one absolute window; `mode` is required with no
 *     default, and the end is required because an override without an end is not an
 *     exception. Date-times are sent NAIVE (no offset): the backend reads a naive
 *     value as wall clock in the resource's zone, which is exactly what "zajtra
 *     zapni o 6:00" means to the person typing it.
 *
 * A 400 from either editor surfaces the server's own message — it names the field
 * and quotes the value, which is more honest than any client-side guess.
 */
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useAddOverrideMutation, useSetAvailabilityMutation } from '../hooks/useResources';
import type { ResourceScheduleDTO } from '../services/boardApi';
import { formatApiDateTime } from '../pages/coordinationModel';

const STATE_LABEL_KEYS: Record<string, string> = {
  available: 'resources.stateAvailable',
  scheduled_off: 'resources.stateScheduledOff',
  override_on: 'resources.stateOverrideOn',
  override_off: 'resources.stateOverrideOff',
};

interface WindowForm {
  days: string;
  from: string;
  to: string;
  tz: string;
}

/**
 * The window editor is a separate component mounted with a `key` derived from the
 * server's window: its state initializes from the schedule it was mounted with, and
 * when the server's window changes (a save, or another writer) the identity changes
 * and React remounts it onto the fresh values. No effect copying props into state —
 * the pattern the react-hooks lint calls cascading renders.
 */
function WindowEditor({ resourceKey, schedule }: { resourceKey: string; schedule: ResourceScheduleDTO }) {
  const { t } = useTranslation();
  const setWindow = useSetAvailabilityMutation();
  const [form, setForm] = useState<WindowForm>(() => ({
    days: schedule.days ?? 'Mon-Fri',
    from: schedule.from ?? '',
    to: schedule.to ?? '',
    tz: schedule.tz ?? '',
  }));

  const save = () => {
    setWindow
      .mutateAsync({
        key: resourceKey,
        days: form.days,
        from: form.from,
        to: form.to,
        ...(form.tz ? { tz: form.tz } : {}),
      })
      .catch(() => undefined); // the 400 message names the field; it is shown below
  };

  return (
    <div className="resource-window-editor" data-testid={`window-editor-${resourceKey}`}>
      <h3 className="resource-panel-heading">{t('resources.windowHeading')}</h3>
      <div className="resource-window-fields">
        <label>
          {t('resources.fieldDays')}
          <input
            value={form.days}
            placeholder="Mon-Fri"
            data-testid={`window-days-${resourceKey}`}
            onChange={(e) => setForm({ ...form, days: e.target.value })}
          />
        </label>
        <label>
          {t('resources.fieldFrom')}
          <input
            type="time"
            value={form.from}
            data-testid={`window-from-${resourceKey}`}
            onChange={(e) => setForm({ ...form, from: e.target.value })}
          />
        </label>
        <label>
          {t('resources.fieldTo')}
          <input
            type="time"
            value={form.to}
            data-testid={`window-to-${resourceKey}`}
            onChange={(e) => setForm({ ...form, to: e.target.value })}
          />
        </label>
        <label>
          {t('resources.fieldTz')}
          <input
            value={form.tz}
            placeholder="UTC"
            data-testid={`window-tz-${resourceKey}`}
            onChange={(e) => setForm({ ...form, tz: e.target.value })}
          />
        </label>
        <button
          type="button"
          onClick={save}
          disabled={setWindow.isPending}
          data-testid={`window-save-${resourceKey}`}
        >
          {t('resources.windowSave')}
        </button>
      </div>
      {setWindow.error ? (
        <p className="resources-error" data-testid={`window-error-${resourceKey}`}>
          {(setWindow.error as Error).message}
        </p>
      ) : null}
    </div>
  );
}

interface Props {
  resourceKey: string;
  /** null = the schedule read failed; the panel says so, it does not claim "no schedule". */
  schedule: ResourceScheduleDTO | null;
  isAdmin: boolean;
  language: string;
}

export default function ResourceSchedulePanel({ resourceKey, schedule, isAdmin, language }: Props) {
  const { t } = useTranslation();
  const addOverride = useAddOverrideMutation();
  const [overrideForm, setOverrideForm] = useState({ mode: 'on', from: '', to: '', note: '' });

  if (schedule === null) {
    return (
      <p className="resources-error" data-testid={`schedule-error-${resourceKey}`}>
        {t('resources.scheduleError')}
      </p>
    );
  }

  // Identity of the server's window: stable while the window is unchanged, so the
  // editor keeps the owner's in-progress edit across the 10s refetches; it changes
  // exactly when the server's window changed, which is when re-syncing is correct.
  const serverWindowId = [schedule.configured, schedule.days, schedule.from, schedule.to, schedule.tz].join('|');

  const stateKey = STATE_LABEL_KEYS[schedule.state];
  const stateLabel = stateKey ? t(stateKey) : schedule.state;
  const nextFlips = schedule.transitions.slice(0, 4);

  const submitOverride = () => {
    addOverride
      .mutateAsync({
        key: resourceKey,
        mode: overrideForm.mode,
        to: overrideForm.to,
        ...(overrideForm.from ? { from: overrideForm.from } : {}),
        ...(overrideForm.note ? { note: overrideForm.note } : {}),
      })
      .then(() => setOverrideForm((f) => ({ ...f, from: '', to: '', note: '' })))
      .catch(() => undefined);
  };

  return (
    <div className="resource-schedule" data-testid={`schedule-panel-${resourceKey}`}>
      <div className="resource-schedule-state">
        <span className={`resource-state-badge state-${schedule.state}`}>
          {stateLabel}
        </span>
        {schedule.reason ? <span className="resource-schedule-reason">{schedule.reason}</span> : null}
      </div>

      {nextFlips.length > 0 ? (
        <ul className="resource-transitions" data-testid={`transitions-${resourceKey}`}>
          {nextFlips.map((flip, index) => (
            <li key={`${flip.at}-${index}`} className="resource-transition">
              <span className={`resource-transition-kind kind-${flip.kind}`}>
                {flip.kind === 'open' ? t('resources.flipOpen') : t('resources.flipClose')}
              </span>
              <span className="resource-transition-at">
                {flip.atLocal ?? formatApiDateTime(flip.at, language)}
              </span>
              {flip.source === 'override' ? (
                <span className="resource-transition-source">{t('resources.flipFromOverride')}</span>
              ) : null}
            </li>
          ))}
        </ul>
      ) : (
        <p className="resource-transitions-empty">{t('resources.noTransitions')}</p>
      )}

      {schedule.activeOverride ? (
        <p className="resource-active-override" data-testid={`active-override-${resourceKey}`}>
          {schedule.activeOverride.mode === 'on'
            ? t('resources.overrideActiveOn', {
                to: formatApiDateTime(schedule.activeOverride.toAt, language) ?? '',
              })
            : t('resources.overrideActiveOff', {
                to: formatApiDateTime(schedule.activeOverride.toAt, language) ?? '',
              })}
        </p>
      ) : null}

      {isAdmin ? (
        <WindowEditor key={serverWindowId} resourceKey={resourceKey} schedule={schedule} />
      ) : null}

      {isAdmin ? (
        <div className="resource-override-editor" data-testid={`override-editor-${resourceKey}`}>
          <h3 className="resource-panel-heading">{t('resources.overrideHeading')}</h3>
          <div className="resource-override-fields">
            <label>
              {t('resources.fieldMode')}
              <select
                value={overrideForm.mode}
                data-testid={`override-mode-${resourceKey}`}
                onChange={(e) => setOverrideForm({ ...overrideForm, mode: e.target.value })}
              >
                <option value="on">{t('resources.modeOn')}</option>
                <option value="off">{t('resources.modeOff')}</option>
              </select>
            </label>
            <label>
              {t('resources.fieldOverrideFrom')}
              <input
                type="datetime-local"
                value={overrideForm.from}
                data-testid={`override-from-${resourceKey}`}
                onChange={(e) => setOverrideForm({ ...overrideForm, from: e.target.value })}
              />
            </label>
            <label>
              {t('resources.fieldOverrideTo')}
              <input
                type="datetime-local"
                value={overrideForm.to}
                data-testid={`override-to-${resourceKey}`}
                onChange={(e) => setOverrideForm({ ...overrideForm, to: e.target.value })}
              />
            </label>
            <label>
              {t('resources.fieldNote')}
              <input
                value={overrideForm.note}
                data-testid={`override-note-${resourceKey}`}
                onChange={(e) => setOverrideForm({ ...overrideForm, note: e.target.value })}
              />
            </label>
            <button
              type="button"
              onClick={submitOverride}
              disabled={addOverride.isPending || !overrideForm.to}
              data-testid={`override-save-${resourceKey}`}
            >
              {t('resources.overrideSave')}
            </button>
          </div>
          {addOverride.error ? (
            <p className="resources-error" data-testid={`override-error-${resourceKey}`}>
              {(addOverride.error as Error).message}
            </p>
          ) : null}
        </div>
      ) : null}
    </div>
  );
}
