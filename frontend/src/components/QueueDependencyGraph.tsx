/**
 * WIKI4AI-237 (remaining line): the dependency graph of the queue screen.
 * Nodes sit in exactly the order `GET /queue` returned — never sorted here —
 * and an arrow points from an item to what it waits for.
 *
 * Accessibility per the card: blocked = DASHED OCTAGON + ⚠ + reasons in the
 * accessible name, free = rounded rect (readable without color, WCAG 1.4.1);
 * each node is ONE focusable role=button group with a full name — no nested
 * interactive elements, the CalendarPage cell anti-pattern is not repeated;
 * Enter/Space highlights edges, ArrowUp/ArrowDown walk the queue.
 */
import { useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import type { StackEntry } from '../services/queueApi';
import { deriveEdges, type GraphEdge } from '../services/queueGraph';
import './QueueDependencyGraph.css';

const PAD = 14;
const NODE_W = 220;
const NODE_H = 46;
const PITCH = 78;
const CANVAS_W = 380;

/** Truncation is cosmetic only — the accessible name always carries the full title. */
function shortTitle(title: string): string {
  return title.length > 26 ? `${title.slice(0, 25)}…` : title;
}

/** Octagon with cut corners — the blocked shape; free nodes use a rounded rect. */
function octagonPath(x: number, y: number, w: number, h: number, cut: number): string {
  return `M ${x + cut} ${y} H ${x + w - cut} L ${x + w} ${y + cut} V ${y + h - cut} L ${x + w - cut} ${y + h} H ${x + cut} L ${x} ${y + h - cut} V ${y + cut} Z`;
}

function edgePath(fromIndex: number, toIndex: number): string {
  const x = PAD + NODE_W;
  const y1 = PAD + fromIndex * PITCH + NODE_H / 2;
  const y2 = PAD + toIndex * PITCH + NODE_H / 2;
  const bulge = 24 + Math.min(48, Math.abs(y1 - y2) / 4);
  return `M ${x} ${y1} C ${x + bulge} ${y1}, ${x + bulge} ${y2}, ${x} ${y2}`;
}

export default function QueueDependencyGraph({ items }: { items: StackEntry[] }) {
  const { t } = useTranslation();
  const [selected, setSelected] = useState<number | null>(null);
  const nodeRefs = useRef(new Map<number, SVGGElement>());

  const edges = deriveEdges(items);
  const indexById = new Map(items.map((i, idx) => [i.itemId, idx]));
  const height = PAD * 2 + Math.max(0, items.length - 1) * PITCH + NODE_H;

  const focusNode = (itemId: number, delta: number) => {
    const idx = indexById.get(itemId);
    if (idx === undefined) return;
    const target = items[idx + delta];
    if (target) nodeRefs.current.get(target.itemId)?.focus();
  };

  if (items.length === 0) return null;

  return (
    <div className="queue-graph" data-testid="queue-graph">
      <p className="queue-graph-legend">
        <span data-testid="queue-graph-legend-free">{t('queue.graphLegendFree')}</span>
        {' · '}
        <span data-testid="queue-graph-legend-blocked">{t('queue.graphLegendBlocked')}</span>
        {' · '}{t('queue.graphKeyboardHint')}
      </p>

      <svg
        className="queue-graph-svg"
        viewBox={`0 0 ${CANVAS_W} ${height}`}
        width={CANVAS_W}
        height={height}
        role="group"
        aria-label={t('queue.graphAria')}
      >
        <defs>
          <marker id="queue-graph-arrow" viewBox="0 0 10 10" refX="9" refY="5"
            markerWidth="7" markerHeight="7" orient="auto-start-reverse">
            <path className="queue-graph-arrow" d="M 0 0 L 10 5 L 0 10 z" />
          </marker>
        </defs>

        {edges.map((edge: GraphEdge) => {
          const fromIndex = indexById.get(edge.from);
          const toIndex = indexById.get(edge.to);
          if (fromIndex === undefined || toIndex === undefined) return null;
          const active = selected === edge.from || selected === edge.to;
          return (
            <path
              key={`${edge.from}->${edge.to}`}
              className={`queue-graph-edge${active ? ' queue-graph-edge-active' : ''}`}
              d={edgePath(fromIndex, toIndex)}
              fill="none"
              markerEnd="url(#queue-graph-arrow)"
              data-testid={`queue-graph-edge-${edge.from}-${edge.to}`}
            />
          );
        })}

        {items.map((item, index) => {
          const x = PAD;
          const y = PAD + index * PITCH;
          const blocked = item.blocked;
          const active = selected === item.itemId;
          const name = [
            `${index + 1}. ${item.title} (#${item.itemId})`,
            blocked
              ? `${t('queue.graphNodeBlocked')}: ${item.waitingOn.join('; ')}`
              : t('queue.graphNodeFree'),
          ].join(' — ');
          return (
            <g
              key={item.itemId}
              ref={(el) => {
                if (el) nodeRefs.current.set(item.itemId, el);
                else nodeRefs.current.delete(item.itemId);
              }}
              className={`queue-graph-node${blocked ? ' queue-graph-node-blocked' : ''}${active ? ' queue-graph-node-active' : ''}`}
              role="button"
              tabIndex={0}
              aria-label={name}
              aria-pressed={active}
              data-testid={`queue-graph-node-${item.itemId}`}
              onClick={() => setSelected(active ? null : item.itemId)}
              onKeyDown={(e) => {
                if (e.key === 'Enter' || e.key === ' ') {
                  e.preventDefault();
                  setSelected(active ? null : item.itemId);
                } else if (e.key === 'ArrowDown') {
                  e.preventDefault();
                  focusNode(item.itemId, 1);
                } else if (e.key === 'ArrowUp') {
                  e.preventDefault();
                  focusNode(item.itemId, -1);
                }
              }}
            >
              {blocked ? (
                <path className="queue-graph-shape" d={octagonPath(x, y, NODE_W, NODE_H, 12)} />
              ) : (
                <rect className="queue-graph-shape" x={x} y={y} width={NODE_W} height={NODE_H} rx={10} />
              )}
              <text className="queue-graph-title" x={x + 12} y={y + 20}>
                {blocked ? '⚠ ' : ''}{shortTitle(item.title)}
              </text>
              <text className="queue-graph-sub" x={x + 12} y={y + 37}>
                #{item.itemId} · {item.priority} · {t(`queue.status.${item.status}`)}
              </text>
            </g>
          );
        })}
      </svg>

      {/* The same graph as text: a screen reader (and anyone skimming) gets
          every edge as one sentence. */}
      <ul className="queue-graph-edges-text" aria-label={t('queue.graphEdgesAria')}>
        {edges.map((edge) => (
          <li key={`text-${edge.from}->${edge.to}`}>
            {t('queue.graphEdgeLabel', {
              from: `#${edge.from} ${items.find((i) => i.itemId === edge.from)?.title ?? ''}`.trim(),
              to: `#${edge.to} ${items.find((i) => i.itemId === edge.to)?.title ?? ''}`.trim(),
            })}
          </li>
        ))}
        {edges.length === 0 && <li>{t('queue.graphNoEdges')}</li>}
      </ul>
    </div>
  );
}
