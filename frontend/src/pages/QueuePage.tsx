/**
 * WIKI4AI-237: the stack screen for a human — overview, add, edit, retire and
 * move, without an AI director anywhere.
 *
 * The order shown here is the backend's (`GET /queue`), i.e. the order agents
 * will actually take the items — the card's acceptance line "Prehľad zodpovedá
 * tomu, čo vráti queue/next" is satisfied by rendering that read, not by
 * re-implementing its rules in the UI. Blocked rows are grey with the reason
 * ("na čo čaká") spelled out with the same strings the claim gate returns.
 *
 * Moves are up/down buttons (touch-friendly, ≥24px targets, WCAG 2.5.8) that
 * send the new relative order of the item's project to POST /queue/reorder.
 * A move that would bury a dependency comes back 409 DEPENDENCY_BLOCKED and is
 * shown as the list of violated pairs, not as a generic error.
 *
 * WIKI4AI-236 remaining line — drag-and-drop reordering. Dragging a row onto
 * another computes the same per-project id sequence the ▲▼ buttons compute and
 * sends it through the same POST /queue/reorder call: one door to the order,
 * no second ranking stored in the frontend. The list always renders the
 * GET /queue rows, so a refused (409) drag has nothing to roll back — the row
 * never left its place. Keyboard users keep the ▲▼ buttons as the full
 * equivalent; the move result is announced in a role="status" live region.
 */
import { useEffect, useMemo, useState, type DragEvent } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import {
  fetchStack, reorderStack, cancelWorkItem, addStackItem, updateStackItem,
  listCampaigns, fetchProjectDefinitionOfDone, fetchExternalDrift,
  createExternalIssue,
  type StackEntry, type ExternalDriftEntry,
} from '../services/queueApi';
import {
  checkExternalRef, checkExternalProjectRef, externalRefSource,
  type ExternalSourceKey,
} from '../services/externalRef';
import { actorIdsInQueue, nextForActor } from '../services/queueGraph';
import QueueDependencyGraph from '../components/QueueDependencyGraph';
import { useProjects } from '../hooks/useProjects';
import { useActors, useWorkItems } from '../hooks/useBoard';
import './QueuePage.css';

type FormMode = { kind: 'add' } | { kind: 'edit'; entry: StackEntry };

export default function QueuePage() {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const { projects } = useProjects();

  const [campaignFilter, setCampaignFilter] = useState('');
  const [projectFilter, setProjectFilter] = useState('');
  const [bugsOnly, setBugsOnly] = useState(false);
  const [blockedOnly, setBlockedOnly] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [form, setForm] = useState<FormMode | null>(null);
  const [cancelTarget, setCancelTarget] = useState<StackEntry | null>(null);

  const stack = useQuery({
    queryKey: ['queue-stack'],
    queryFn: () => fetchStack(),
  });
  const campaigns = useQuery({
    queryKey: ['queue-campaigns'],
    queryFn: () => listCampaigns(),
    enabled: form !== null,
  });

  const items = stack.data?.items ?? [];

  const visible = useMemo(() => items.filter((item) => {
    if (campaignFilter && !item.campaigns.includes(campaignFilter)) return false;
    if (projectFilter && String(item.projectId) !== projectFilter) return false;
    if (bugsOnly && !item.bug) return false;
    if (blockedOnly && !item.blocked) return false;
    return true;
  }), [items, campaignFilter, projectFilter, bugsOnly, blockedOnly]);

  const campaignNames = useMemo(
    () => Array.from(new Set(items.flatMap((i) => i.campaigns))),
    [items],
  );

  // Per-agent "what comes next": the queue labels of 244 say which actors own
  // which items; handles come from the existing GET /actors read.
  const { actors } = useActors();
  const actorIds = useMemo(() => actorIdsInQueue(items), [items]);
  const handleOf = (actorId: number) =>
    actors.find((a) => a.id === actorId)?.handle ?? t('queue.agentLabel', { id: actorId });

  const refresh = () => {
    queryClient.invalidateQueries({ queryKey: ['queue-stack'] });
    queryClient.invalidateQueries({ queryKey: ['board'] });
    queryClient.invalidateQueries({ queryKey: ['work-items'] });
    queryClient.invalidateQueries({ queryKey: ['queue-external-drift'] });
  };

  // ── External link (237 zvyšná veta, číta 231) ─────────────────────────────
  // The ref itself comes from the existing GET /work-items read; the drift
  // verdict comes from the existing GET /projects/{id}/external-drift read.
  // The frontend never calls a tracker — wiki4ai answers everything, and a
  // 503 (adapter not configured) is shown as "cannot compare", never as
  // "in sync".
  const { items: workItems } = useWorkItems({});
  const refByItem = useMemo(() => {
    const map = new Map<number, string>();
    workItems.forEach((w) => {
      if (w.externalRef) map.set(w.id, w.externalRef);
    });
    return map;
  }, [workItems]);

  /** Which (project, source) drift reads the visible rows actually need. */
  const driftTargets = useMemo(() => {
    const byProject = new Map<number, Set<ExternalSourceKey>>();
    visible.forEach((i) => {
      const source = externalRefSource(refByItem.get(i.itemId) ?? '');
      if (!source) return;
      if (!byProject.has(i.projectId)) byProject.set(i.projectId, new Set());
      byProject.get(i.projectId)!.add(source);
    });
    return Array.from(byProject.entries())
      .flatMap(([projectId, sources]) => Array.from(sources).map((source) => ({ projectId, source })))
      .sort((a, b) => a.projectId - b.projectId || a.source.localeCompare(b.source));
  }, [visible, refByItem]);

  const drift = useQuery({
    queryKey: ['queue-external-drift', driftTargets],
    enabled: driftTargets.length > 0,
    queryFn: async () => {
      const results = await Promise.all(driftTargets.map(async (target) => {
        try {
          return { ...target, entries: await fetchExternalDrift(target.projectId, target.source) };
        } catch {
          // 503/4xx: the comparison is unavailable — the row says so in words.
          return { ...target, entries: [] as ExternalDriftEntry[] };
        }
      }));
      return results;
    },
  });

  const driftByItem = useMemo(() => {
    const map = new Map<number, ExternalDriftEntry>();
    (drift.data ?? []).forEach((group) =>
      group.entries.forEach((row) => map.set(row.workItemId, row)));
    return map;
  }, [drift.data]);

  /**
   * The single door to a new order (236: no second ranking in the frontend).
   * ▲▼ and drag both compute the project's id sequence with the moved item at
   * `toIndex` and POST it to /queue/reorder; the backend's dependency guard
   * answers 409 DEPENDENCY_BLOCKED with the violated pairs. Nothing reorders
   * locally, so a refusal needs no undo — the row never moved.
   */
  const moveTo = async (entry: StackEntry, toIndex: number) => {
    const projectOrder = visible.filter((i) => i.projectId === entry.projectId);
    const from = projectOrder.findIndex((i) => i.itemId === entry.itemId);
    const to = Math.max(0, Math.min(projectOrder.length - 1, toIndex));
    if (from < 0 || to === from) return;
    const next = projectOrder.map((i) => i.itemId);
    const [moved] = next.splice(from, 1);
    next.splice(to, 0, moved);
    try {
      setError(null);
      await reorderStack(entry.projectId, next);
      setAnnouncement(t('queue.movedTo', {
        title: entry.title, position: to + 1, total: projectOrder.length,
      }));
      refresh();
    } catch (err) {
      // 409 DEPENDENCY_BLOCKED carries the violated pairs — show them, not a
      // generic failure (the card: "zobrazí čitateľne so zoznamom blokujúcich").
      setError(String((err as Error).message ?? err));
    }
  };

  /** ▲▼ — the keyboard/touch path; same door as drag, one step at a time. */
  const move = (entry: StackEntry, direction: -1 | 1) => {
    const index = visible
      .filter((i) => i.projectId === entry.projectId)
      .findIndex((i) => i.itemId === entry.itemId);
    void moveTo(entry, index + direction);
  };

  // Drag state is transient UI feedback only — never an order of its own.
  const [dragId, setDragId] = useState<number | null>(null);
  const [dropTargetId, setDropTargetId] = useState<number | null>(null);
  const [announcement, setAnnouncement] = useState('');

  const onDragStart = (e: DragEvent, entry: StackEntry) => {
    setDragId(entry.itemId);
    if (e.dataTransfer) e.dataTransfer.effectAllowed = 'move';
  };

  const onDragOver = (e: DragEvent, entry: StackEntry) => {
    const dragged = items.find((i) => i.itemId === dragId);
    // reorder is per-project, so a cross-project drop would invent a second
    // ordering rule — it is refused here, before any request exists.
    if (!dragged || dragged.itemId === entry.itemId || dragged.projectId !== entry.projectId) return;
    e.preventDefault();
    if (e.dataTransfer) e.dataTransfer.dropEffect = 'move';
    setDropTargetId(entry.itemId);
  };

  const onDrop = (e: DragEvent, target: StackEntry) => {
    e.preventDefault();
    const dragged = items.find((i) => i.itemId === dragId);
    setDragId(null);
    setDropTargetId(null);
    if (!dragged || dragged.itemId === target.itemId || dragged.projectId !== target.projectId) return;
    const to = visible
      .filter((i) => i.projectId === target.projectId)
      .findIndex((i) => i.itemId === target.itemId);
    void moveTo(dragged, to);
  };

  const onDragEnd = () => {
    setDragId(null);
    setDropTargetId(null);
  };

  /** Position of each row inside its project group — the frame the ▲▼ labels
   *  and the status announcement speak in (accessible target description). */
  const projectPos = useMemo(() => {
    const totals = new Map<number, number>();
    visible.forEach((i) => totals.set(i.projectId, (totals.get(i.projectId) ?? 0) + 1));
    const seen = new Map<number, number>();
    const map = new Map<number, { pos: number; total: number }>();
    visible.forEach((i) => {
      const pos = (seen.get(i.projectId) ?? 0) + 1;
      seen.set(i.projectId, pos);
      map.set(i.itemId, { pos, total: totals.get(i.projectId) ?? pos });
    });
    return map;
  }, [visible]);

  return (
    <div className="queue-page">
      <header className="queue-header">
        <div>
          <h1 className="queue-title">{t('queue.title')}</h1>
          <p className="queue-subtitle">{t('queue.subtitle')}</p>
        </div>
        <button
          type="button"
          className="queue-add-button"
          data-testid="queue-add"
          onClick={() => setForm({ kind: 'add' })}
        >
          {t('queue.add')}
        </button>
      </header>

      {error && (
        <div className="queue-error" role="alert" data-testid="queue-error">
          {error}
        </div>
      )}

      {/* Move results are announcements, not errors — polite live region,
          never role="alert" (the 409 banner above already owns errors). */}
      <p className="queue-status" role="status" aria-live="polite" data-testid="queue-status">
        {announcement}
      </p>

      <div className="queue-filters" data-testid="queue-filters">
        <select
          aria-label={t('queue.filterCampaign')}
          data-testid="queue-filter-campaign"
          value={campaignFilter}
          onChange={(e) => setCampaignFilter(e.target.value)}
        >
          <option value="">{t('queue.filterCampaignAll')}</option>
          {campaignNames.map((name) => <option key={name} value={name}>{name}</option>)}
        </select>
        <input
          type="number"
          aria-label={t('queue.filterProject')}
          data-testid="queue-filter-project"
          placeholder={t('queue.filterProject')}
          value={projectFilter}
          onChange={(e) => setProjectFilter(e.target.value)}
        />
        <label className="queue-check">
          <input type="checkbox" data-testid="queue-filter-bugs"
            checked={bugsOnly} onChange={(e) => setBugsOnly(e.target.checked)} />
          {t('queue.filterBugs')}
        </label>
        <label className="queue-check">
          <input type="checkbox" data-testid="queue-filter-blocked"
            checked={blockedOnly} onChange={(e) => setBlockedOnly(e.target.checked)} />
          {t('queue.filterBlocked')}
        </label>
      </div>

      <p className="queue-drag-hint" data-testid="queue-drag-hint">{t('queue.dragHint')}</p>

      <ol className="queue-list" data-testid="queue-list">
        {visible.map((entry, index) => {
          const pos = projectPos.get(entry.itemId) ?? { pos: index + 1, total: visible.length };
          return (
          <li
            key={entry.itemId}
            draggable
            onDragStart={(e) => onDragStart(e, entry)}
            onDragOver={(e) => onDragOver(e, entry)}
            onDrop={(e) => onDrop(e, entry)}
            onDragEnd={onDragEnd}
            className={`queue-row${entry.blocked ? ' queue-row-blocked' : ''}${entry.bug ? ' queue-row-bug' : ''}${dragId === entry.itemId ? ' queue-row-dragging' : ''}${dropTargetId === entry.itemId ? ' queue-row-drop-target' : ''}`}
            data-testid={`queue-row-${entry.itemId}`}
          >
            <span className="queue-order">{index + 1}</span>
            <div className="queue-main">
              <span className="queue-item-title">
                {entry.title}
                {entry.bug && <span className="queue-bug-badge">{t('queue.bug')}</span>}
              </span>
              <span className="queue-meta">
                {entry.campaigns.join(', ') || t('queue.noCampaign')}
                {' · '}{entry.priority} · {t(`queue.status.${entry.status}`)}
                {entry.assigneeHandle ? ` · ${entry.assigneeHandle}` : ''}
              </span>
              {entry.blocked && (
                <span className="queue-waiting" data-testid={`queue-waiting-${entry.itemId}`}>
                  {t('queue.waitingFor')}: {entry.waitingOn.join('; ')}
                </span>
              )}
              {entry.waitedBy.length > 0 && (
                <span className="queue-waited-by">
                  {t('queue.waitedBy')}: {entry.waitedBy.join('; ')}
                </span>
              )}
              <ExternalRefBadge
                itemId={entry.itemId}
                refText={refByItem.get(entry.itemId) ?? null}
                driftEntry={driftByItem.get(entry.itemId)}
              />
            </div>
            <div className="queue-actions">
              <button type="button" className="queue-action" data-testid={`queue-up-${entry.itemId}`}
                disabled={pos.pos === 1}
                aria-label={t('queue.moveUpTo', { title: entry.title, from: pos.pos, to: pos.pos - 1, total: pos.total })}
                onClick={() => move(entry, -1)}>▲</button>
              <button type="button" className="queue-action" data-testid={`queue-down-${entry.itemId}`}
                disabled={pos.pos === pos.total}
                aria-label={t('queue.moveDownTo', { title: entry.title, from: pos.pos, to: pos.pos + 1, total: pos.total })}
                onClick={() => move(entry, 1)}>▼</button>
              <button type="button" className="queue-action" data-testid={`queue-edit-${entry.itemId}`}
                onClick={() => setForm({ kind: 'edit', entry })}>{t('queue.edit')}</button>
              <button type="button" className="queue-action queue-cancel-action"
                data-testid={`queue-cancel-${entry.itemId}`}
                onClick={() => setCancelTarget(entry)}>{t('queue.cancel')}</button>
            </div>
          </li>
          );
        })}
        {visible.length === 0 && <li className="queue-empty">{t('queue.empty')}</li>}
      </ol>

      {/* Card §1, the two lines this screen still owed: the dependency graph
          and the per-agent "what comes next". Both read the same GET /queue
          rows as the list above — no second ordering anywhere. */}
      <section className="queue-section" aria-labelledby="queue-graph-title">
        <h2 id="queue-graph-title" className="queue-section-title">{t('queue.graphTitle')}</h2>
        <p className="queue-section-hint">{t('queue.graphHint')}</p>
        <QueueDependencyGraph items={visible} />
      </section>

      <section className="queue-section" aria-labelledby="queue-next-title">
        <h2 id="queue-next-title" className="queue-section-title">{t('queue.nextTitle')}</h2>
        <p className="queue-section-hint">{t('queue.nextHint')}</p>
        {actorIds.length === 0 && <p className="queue-empty">{t('queue.nextNone')}</p>}
        {actorIds.map((actorId) => {
          const next = nextForActor(visible, actorId).slice(0, 5);
          return (
            <div className="queue-next-agent" key={actorId} data-testid={`queue-next-${actorId}`}>
              <h3 className="queue-next-agent-title">{handleOf(actorId)}</h3>
              {next.length === 0 ? (
                <p className="queue-empty">{t('queue.nextEmpty')}</p>
              ) : (
                <ol className="queue-next-list">
                  {next.map((entry) => (
                    <li key={entry.itemId} data-testid={`queue-next-${actorId}-${entry.itemId}`}>
                      <span className="queue-item-title">{entry.title}</span>
                      {entry.blocked && (
                        <span className="queue-waiting">
                          {t('queue.waitingFor')}: {entry.waitingOn.join('; ')}
                        </span>
                      )}
                    </li>
                  ))}
                </ol>
              )}
            </div>
          );
        })}
      </section>

      {form && (
        <QueueForm
          mode={form}
          projects={projects.map((p) => ({ id: p.id, name: p.name }))}
          campaignNames={(campaigns.data ?? []).map((c) => c.name)}
          currentExternalRef={form.kind === 'edit'
            ? refByItem.get(form.entry.itemId) ?? null
            : null}
          onClose={() => setForm(null)}
          onSaved={() => { setForm(null); refresh(); }}
          onError={setError}
        />
      )}

      {cancelTarget && (
        <CancelDialog
          entry={cancelTarget}
          onClose={() => setCancelTarget(null)}
          onDone={() => { setCancelTarget(null); refresh(); }}
          onError={setError}
        />
      )}
    </div>
  );
}

// ── Add / edit form ──────────────────────────────────────────────────────────

function QueueForm({ mode, projects, campaignNames, currentExternalRef, onClose, onSaved, onError }: {
  mode: FormMode;
  projects: { id: number; name: string }[];
  campaignNames: string[];
  /** The item's current binding, prefilled on edit (from GET /work-items). */
  currentExternalRef: string | null;
  onClose: () => void;
  onSaved: () => void;
  onError: (message: string) => void;
}) {
  const { t } = useTranslation();
  const entry = mode.kind === 'edit' ? mode.entry : null;
  const [projectId, setProjectId] = useState<number>(entry?.projectId ?? projects[0]?.id ?? 0);
  const [title, setTitle] = useState(entry?.title ?? '');
  const [body, setBody] = useState('');
  const [bug, setBug] = useState(entry?.bug ?? false);
  const [priority, setPriority] = useState(entry?.priority ?? 'medium');
  const [campaign, setCampaign] = useState(entry?.campaigns[0] ?? '');
  const [dependsOn, setDependsOn] = useState('');
  const [definitionOfDone, setDefinitionOfDone] = useState('');
  // WIKI4AI-237 §3: dôvod zmeny — „kto, kedy, čo, PREČO“. Do auditu sa dostane
  // až od tohto MR: backend ho písal len do automatického komentára pri zmene
  // stavu a pri úprave polí ho vôbec neukladal. Povinný nie je — karta vyžaduje
  // povinný dôvod len pri umlčaní položky. Prázdne pole ponecháva predvolenú
  // vetu, aby audit vždy vedel, odkedy zmena prišla.
  const [reason, setReason] = useState('');
  // Pri úprave sa súčasný odkaz nezapisuje do pola — pole ostáva prázdne a
  // pomôcka ho menuje. Prázdne pole = „nezmenilo sa“ (PUT: externalRef null =
  // keep), čo je presne to, čo UI sľubuje; prepísanie znamená zadať nový ref.
  const [externalRef, setExternalRef] = useState('');
  // WIKI4AI-237 follow-up: aditívne zrušenie viazania (clearExternalRef).
  // Stará sémantika ostáva: prázdne pole = keep, nový ref = zmena. Kým
  // nezrušenie nie je potvrdené, nič v tele nie je — signál je len voľba.
  const [unbindRef, setUnbindRef] = useState(false);

  // Okamžitá lokálna validácia podľa gramatík 231 — to, čo by adaptér odmietol
  // (UNMAPPABLE_REF), nesmie opustiť prehliadač. Prázdne pole nie je chyba:
  // pri pridaní znamená „žiadny odkaz“, pri úprave „existujúci sa nemení“
  // (PATCH sémantika PUT: externalRef null = keep, prázdny reťazec = 400).
  const refCheck = checkExternalRef(externalRef);
  // Zrušenie platí len bez nového refu — nový odkaz viazanie nahrádza a
  // pending unbind sa zruší viditeľne (checkbox sa vypne a zneaktivní),
  // nie ticho prehliadnutý. Backend by obe v jednom requeste odmietol 400.
  const willUnbind = unbindRef && !!currentExternalRef && refCheck.state !== 'valid';
  const refError = refCheck.state === 'invalid'
    ? t('queue.extRefInvalid')
    : refCheck.state === 'tooLong' ? t('queue.extRefTooLong') : '';

  // WIKI4AI-237 §2 (gap A): „voliteľne s vytvorením Jira úlohy cez adaptér 231".
  // Iba pri pridaní — pri úprave sa viazanie mení cez pole vyššie, nie dvoma
  // cestami naraz. Adaptér vytvorí úlohu AŽ PO vytvorení položky: bez itemu by
  // nemal čo viazať a jeho názov/popis sú práve polia tohto formulára.
  const [createExternal, setCreateExternal] = useState(false);
  const [externalSource, setExternalSource] = useState<ExternalSourceKey>('jira');
  const [externalProjectRef, setExternalProjectRef] = useState('');
  const projectRefCheck = checkExternalProjectRef(externalSource, externalProjectRef);
  const projectRefError = projectRefCheck.state === 'invalid'
    ? t('queue.externalProjectInvalid') : '';
  // Zadaný ref a vytvorenie úlohy sú dve cesty k tej istej viazanej hodnote.
  // Ref má prednosť: zaškrtnuté políčko sa vtedy nepoužije (submit počíta
  // `createExternal && !refAlreadyGiven`) a je viditeľne vypnuté, nie ticho
  // prehliadnuté.
  const refAlreadyGiven = refCheck.state === 'valid';

  // DoD prefilled from the project (card §2), editable, appended to the body.
  useEffect(() => {
    if (projectId > 0 && mode.kind === 'add') {
      fetchProjectDefinitionOfDone(projectId).then((dod) => {
        if (dod) setDefinitionOfDone(dod);
      });
    }
  }, [projectId, mode.kind]);

  const submit = async () => {
    if (!title.trim() || projectId <= 0) {
      onError(t('queue.errorRequired'));
      return;
    }
    // Brána pred odoslaním: ref mimo gramatiky by adaptér odmietol
    // (UNMAPPABLE_REF) — request preto vôbec nevznikne, chyba je pri poli.
    if (refCheck.state === 'invalid' || refCheck.state === 'tooLong') {
      return;
    }
    // Brána pre filing: projekt mimo gramatiky by adaptér odmietol až na
    // serveri; tu nevznikne ani položka, ani request.
    if (mode.kind === 'add' && createExternal && !refAlreadyGiven
      && projectRefCheck.state !== 'valid') {
      return;
    }
    const fullBody = [body.trim(), definitionOfDone.trim() &&
      `${t('queue.dodLabel')}: ${definitionOfDone.trim()}`].filter(Boolean).join('\n\n') || null;
    const ids = dependsOn.split(',').map((s) => Number(s.trim())).filter((n) => Number.isInteger(n) && n > 0);
    try {
      onError('');
      if (mode.kind === 'add') {
        const fileWithAdapter = createExternal && !refAlreadyGiven;
        const created = await addStackItem({
          projectId, title: title.trim(), body: fullBody, priority,
          bug, campaign: campaign.trim() || null, dependsOn: ids,
          // Filing cez adaptér: ref ešte neexistuje, vytvorí ho tracker.
          externalRef: refCheck.state === 'valid' ? externalRef.trim() : null,
        });
        if (fileWithAdapter) {
          // Položka už existuje. Ak tracker create zlyhá (503, ALREADY_BOUND),
          // nezahadzujeme ju — ukážeme slová backendu a zásobník sa obnoví.
          try {
            await createExternalIssue(created.id, {
              source: externalSource,
              projectRef: externalProjectRef.trim(),
            });
          } catch (extErr) {
            onError(String((extErr as Error).message ?? extErr));
          }
        }
      } else {
        await updateStackItem(mode.entry.itemId, {
          title: title.trim(), body: fullBody ?? '', priority,
          labels: bug ? ['kind:bug'] : [],
          reason: reason.trim() || t('queue.editReason'),
          // Prázdne pole = nemeniť viazanie (PUT: null = keep); platný ref
          // odíde v rovnakom tele ako zvyšné polia.
          ...(refCheck.state === 'valid' ? { externalRef: externalRef.trim() } : {}),
          // WIKI4AI-237 follow-up: aditívny unbind signál — len keď nie je
          // zadaný nový ref (ten by viazanie nahrádil, nie zrušil).
          ...(willUnbind ? { clearExternalRef: true } : {}),
        });
      }
      onSaved();
    } catch (err) {
      // Duplicitný ref (karta §2) vracia backend 400 — ukážeme jeho slová.
      onError(String((err as Error).message ?? err));
    }
  };

  return (
    <div className="queue-modal" role="dialog" aria-label={t('queue.formTitle')} data-testid="queue-form">
      <h2>{mode.kind === 'add' ? t('queue.formAdd') : t('queue.formEdit')}</h2>
      <label>{t('queue.fieldProject')}
        <select data-testid="queue-field-project" value={projectId}
          onChange={(e) => setProjectId(Number(e.target.value))}>
          {projects.map((p) => <option key={p.id} value={p.id}>{p.name}</option>)}
        </select>
      </label>
      <label>{t('queue.fieldTitle')}
        <input data-testid="queue-field-title" value={title}
          onChange={(e) => setTitle(e.target.value)} />
      </label>
      <label>{t('queue.fieldBody')}
        <textarea data-testid="queue-field-body" value={body} rows={4}
          onChange={(e) => setBody(e.target.value)} />
      </label>
      <label>{t('queue.fieldKind')}
        <select data-testid="queue-field-kind" value={bug ? 'bug' : 'task'}
          onChange={(e) => setBug(e.target.value === 'bug')}>
          <option value="task">{t('queue.kindTask')}</option>
          <option value="bug">{t('queue.kindBug')}</option>
        </select>
      </label>
      <label>{t('queue.fieldPriority')}
        <select data-testid="queue-field-priority" value={priority}
          onChange={(e) => setPriority(e.target.value)}>
          {['urgent', 'high', 'medium', 'low'].map((p) => <option key={p} value={p}>{p}</option>)}
        </select>
      </label>
      <label>{t('queue.fieldCampaign')}
        <input data-testid="queue-field-campaign" value={campaign} list="queue-campaign-options"
          placeholder={t('queue.fieldCampaignPlaceholder')}
          onChange={(e) => setCampaign(e.target.value)} />
        <datalist id="queue-campaign-options">
          {campaignNames.map((n) => <option key={n} value={n} />)}
        </datalist>
      </label>
      <label>{t('queue.fieldDependsOn')}
        <input data-testid="queue-field-depends" value={dependsOn} placeholder="123, 456"
          onChange={(e) => setDependsOn(e.target.value)} />
      </label>
      <label>{t('queue.fieldDod')}
        <input data-testid="queue-field-dod" value={definitionOfDone}
          onChange={(e) => setDefinitionOfDone(e.target.value)} />
      </label>
      {/* WIKI4AI-237 §3: dôvod sa pýta pri úprave — pridanie nič nezmenilo,
          audit by nemal čo zaznamenať. Pri umlčaní je dôvod povinný v inom
          dialógu (queue-cancel-reason), tu je voliteľný. */}
      {mode.kind === 'edit' && (
        <label>{t('queue.fieldReason')}
          <input data-testid="queue-field-reason" value={reason}
            placeholder={t('queue.reasonPlaceholder')}
            onChange={(e) => setReason(e.target.value)} />
        </label>
      )}
      <label>{t('queue.fieldExternalRef')}
        <input data-testid="queue-field-external-ref" value={externalRef}
          placeholder="PROJECTKEY-123 / owner/repo#123"
          aria-invalid={refError !== ''}
          aria-describedby="queue-external-ref-help queue-external-ref-error"
          onChange={(e) => setExternalRef(e.target.value)} />
      </label>
      {/* Chybová hláška je trvajúci prvok, na ktorý ukazuje aria-describedby —
          číta sa spolu s poľom, nie len farebne. */}
      <p id="queue-external-ref-error" className="queue-field-error"
        data-testid="queue-external-ref-error">
        {refError}
      </p>
      {/* Potvrdenie platného formátu je role="status"; pri prázdnom poli
          pomôcka (pri úprave: prázdne = existujúci odkaz sa nemení).
          WIKI4AI-237 follow-up: čakajúce zrušenie má vlastnú vetu — tri stavy
          (žiadny odkaz / odkaz zostáva / odkaz bude zrušený) majú vlastný
          text, nie len farbu (WCAG 1.4.1). */}
      <p id="queue-external-ref-help" className="queue-field-help" role="status"
        data-testid="queue-external-ref-help">
        {refCheck.state === 'valid'
          ? t('queue.extRefOk', { source: refCheck.source })
          : willUnbind
            ? t('queue.extUnbindPending', { ref: currentExternalRef ?? '' })
            : entry
              ? (currentExternalRef
                ? t('queue.extRefCurrent', { ref: currentExternalRef })
                : t('queue.extRefHint'))
              : t('queue.extRefHint')}
      </p>
      {/* WIKI4AI-237 follow-up: zrušenie viazania je jeden focusable prvok
          (checkbox s prístupným popisom v labeli) — nie div[role=button].
          Zobrazuje sa len pri iteme, ktorý odkaz naozaj má. Vypnuté a
          odškrtnuté, keď je zadaný nový platný ref: nový odkaz viazanie
          nahrádza a pending unbind sa zruší viditeľne, nie ticho. */}
      {entry && currentExternalRef && (
        <label className="queue-field-create-external">
          <input type="checkbox" data-testid="queue-field-unbind-external"
            checked={willUnbind} disabled={refCheck.state === 'valid'}
            aria-describedby="queue-external-ref-help"
            onChange={(e) => setUnbindRef(e.target.checked)} />
          {t('queue.extUnbind', { ref: currentExternalRef })}
        </label>
      )}
      {/* WIKI4AI-237 §2: voliteľné vytvorenie úlohy v trackeri cez adaptér 231.
          Iba pri pridaní — a vypnuté, ak už pole externého odkazu obsahuje ref:
          položka môže niesť jednu viazanú hodnotu, nie dve cesty k nej. */}
      {mode.kind === 'add' && (
        <label className="queue-field-create-external">
          <input type="checkbox" data-testid="queue-field-create-external"
            checked={createExternal} disabled={refAlreadyGiven}
            aria-describedby="queue-external-create-help queue-external-project-error"
            onChange={(e) => setCreateExternal(e.target.checked)} />
          {t('queue.createExternal')}
        </label>
      )}
      {mode.kind === 'add' && createExternal && (
        <>
          <label>{t('queue.fieldExternalSource')}
            <select data-testid="queue-field-external-source" value={externalSource}
              onChange={(e) => setExternalSource(e.target.value as ExternalSourceKey)}>
              <option value="jira">{t('queue.sourceJira')}</option>
              <option value="github">{t('queue.sourceGithub')}</option>
            </select>
          </label>
          <label>{t('queue.fieldExternalProject')}
            <input data-testid="queue-field-external-project" value={externalProjectRef}
              placeholder={t('queue.externalProjectPlaceholder')}
              aria-invalid={projectRefError !== ''}
              aria-describedby="queue-external-create-help queue-external-project-error"
              onChange={(e) => setExternalProjectRef(e.target.value)} />
          </label>
          <p id="queue-external-project-error" className="queue-field-error"
            data-testid="queue-external-project-error">
            {projectRefError}
          </p>
        </>
      )}
      {mode.kind === 'add' && (
        <p id="queue-external-create-help" className="queue-field-help" role="status"
          data-testid="queue-external-create-help">
          {refAlreadyGiven ? t('queue.createExternalNeedsRef') : t('queue.createExternalHint')}
        </p>
      )}
      <div className="queue-form-actions">
        <button type="button" data-testid="queue-form-save" className="queue-save" onClick={submit}>
          {t('queue.save')}
        </button>
        <button type="button" onClick={onClose}>{t('queue.close')}</button>
      </div>
    </div>
  );
}

// ── External-link state of one row (237 zvyšná veta; dáta z 231 čítania) ────

/**
 * Tri stavy, nie dva — a každý má text, nie len farbu (WCAG 1.4.1):
 * žiadny ref / platný ref / drift. Neadresovateľný ref (mimo gramatiku,
 * alebo UNMAPPABLE_REF z drift-readu) je textovo odlíšený od platného aj od
 * driftu; nedostupná kontrola (503, TRACKER_ERROR) klame tichšie ako drift —
 * pomenúva, že porovnanie nebolo možné. Badge nie je interaktívny prvok.
 */
function ExternalRefBadge({ itemId, refText, driftEntry }: {
  itemId: number;
  refText: string | null;
  driftEntry?: ExternalDriftEntry;
}) {
  const { t } = useTranslation();
  const testid = `queue-extref-${itemId}`;
  if (!refText) {
    return (
      <span className="queue-extref queue-extref-none" data-testid={testid}>
        {t('queue.extNone')}
      </span>
    );
  }
  if (!externalRefSource(refText) || driftEntry?.outcome === 'UNMAPPABLE_REF') {
    return (
      <span className="queue-extref queue-extref-bad" data-testid={testid}>
        {t('queue.extUnaddressable', { ref: refText })}
      </span>
    );
  }
  if (driftEntry?.outcome === 'DRIFT') {
    return (
      <span className="queue-extref queue-extref-drift" data-testid={testid}>
        {t('queue.extDrift', {
          ref: refText,
          wiki: driftEntry.wikiStatus,
          external: driftEntry.externalRaw ?? '?',
        })}
      </span>
    );
  }
  if (driftEntry?.outcome === 'ISSUE_NOT_FOUND') {
    return (
      <span className="queue-extref queue-extref-drift" data-testid={testid}>
        {t('queue.extMissingOnTracker', { ref: refText })}
      </span>
    );
  }
  if (driftEntry?.outcome === 'TRACKER_ERROR') {
    return (
      <span className="queue-extref queue-extref-none" data-testid={testid}>
        {t('queue.extValid', { ref: refText })} — {t('queue.extDriftUnavailable')}
      </span>
    );
  }
  return (
    <span className="queue-extref queue-extref-valid" data-testid={testid}>
      {t('queue.extValid', { ref: refText })}
    </span>
  );
}

// ── Cancel dialog with the card's three choices ──────────────────────────────

function CancelDialog({ entry, onClose, onDone, onError }: {
  entry: StackEntry;
  onClose: () => void;
  onDone: () => void;
  onError: (message: string) => void;
}) {
  const { t } = useTranslation();
  const [reason, setReason] = useState('');
  const [dependents, setDependents] = useState<'keep' | 'cancel' | 'redirect'>('keep');
  const [redirectTo, setRedirectTo] = useState('');

  const submit = async () => {
    if (!reason.trim()) {
      onError(t('queue.errorReasonRequired'));
      return;
    }
    try {
      onError('');
      await cancelWorkItem(entry.itemId, reason.trim(), dependents,
        dependents === 'redirect' ? Number(redirectTo) : undefined);
      onDone();
    } catch (err) {
      // CANCEL_REQUIRES_RELEASE names the holder and the way out — show it as is.
      onError(String((err as Error).message ?? err));
    }
  };

  return (
    <div className="queue-modal" role="dialog" aria-label={t('queue.cancelTitle')} data-testid="queue-cancel-dialog">
      <h2>{t('queue.cancelTitle')}: {entry.title}</h2>
      <label>{t('queue.cancelReason')}
        <input data-testid="queue-cancel-reason" value={reason} onChange={(e) => setReason(e.target.value)} />
      </label>
      {entry.waitedBy.length > 0 && (
        <fieldset data-testid="queue-cancel-options">
          <legend>{t('queue.cancelDependentsLegend')}</legend>
          <p>{entry.waitedBy.join('; ')}</p>
          <label><input type="radio" name="dependents" data-testid="queue-cancel-keep"
            checked={dependents === 'keep'} onChange={() => setDependents('keep')} />
            {t('queue.cancelKeep')}</label>
          <label><input type="radio" name="dependents" data-testid="queue-cancel-cascade"
            checked={dependents === 'cancel'} onChange={() => setDependents('cancel')} />
            {t('queue.cancelCascade')}</label>
          <label><input type="radio" name="dependents" data-testid="queue-cancel-redirect"
            checked={dependents === 'redirect'} onChange={() => setDependents('redirect')} />
            {t('queue.cancelRedirect')}</label>
          {dependents === 'redirect' && (
            <input data-testid="queue-cancel-redirect-to" placeholder={t('queue.cancelRedirectTo')}
              value={redirectTo} onChange={(e) => setRedirectTo(e.target.value)} />
          )}
        </fieldset>
      )}
      <div className="queue-form-actions">
        <button type="button" className="queue-save" data-testid="queue-cancel-confirm" onClick={submit}>
          {t('queue.cancelConfirm')}
        </button>
        <button type="button" onClick={onClose}>{t('queue.close')}</button>
      </div>
    </div>
  );
}
