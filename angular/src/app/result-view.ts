import { JsonPipe, PercentPipe } from '@angular/common';
import { Component, computed, input } from '@angular/core';

type Obj = Record<string, unknown>;

interface Citation {
  where: string;
  quote: string;
}

interface TraceEntry {
  name: string;
  arguments: string;
  decision: string | null;
  error: boolean;
}

const isObj = (v: unknown): v is Obj => typeof v === 'object' && v !== null && !Array.isArray(v);
const isScalar = (v: unknown) => v === null || ['string', 'number', 'boolean'].includes(typeof v);

/**
 * Renders the common result shapes of the recipes: status, answer, citations, rankings, metric tables and the
 * tool-call trace. Anything else (and always the full result) is available as raw JSON.
 */
@Component({
  selector: 'app-result-view',
  imports: [JsonPipe, PercentPipe],
  template: `
    @if (status(); as s) {
      <p>
        <span class="badge" [attr.data-kind]="s">{{ s }}</span>
        @if (grounded() !== null) {
          <span class="badge" [attr.data-kind]="grounded() ? 'ok' : 'warn'">{{
            grounded() ? 'grounded' : 'not grounded'
          }}</span>
        }
      </p>
    }

    @if (answer(); as text) {
      <h3>Answer</h3>
      <p class="answer">{{ text }}</p>
    }

    @if (citations().length) {
      <h3>Citations</h3>
      <ol class="citations">
        @for (c of citations(); track $index) {
          <li>
            <code>{{ c.where }}</code>
            <blockquote>{{ c.quote }}</blockquote>
          </li>
        }
      </ol>
    }

    @if (quarantined().length) {
      <h3>Quarantined sources</h3>
      <ul class="quarantine">
        @for (q of quarantined(); track q.id) {
          <li>
            <code>{{ q.id }}</code>
            @for (reason of q.reasons; track reason) {
              <span class="badge" data-kind="blocked">{{ reason }}</span>
            }
          </li>
        }
      </ul>
    }

    @if (unverifiedLinks().length) {
      <h3>Blocked links</h3>
      <ul>
        @for (link of unverifiedLinks(); track link) {
          <li>
            <code>{{ link }}</code>
          </li>
        }
      </ul>
    }

    @if (report().length) {
      <h3>Report</h3>
      <dl class="report">
        @for (entry of report(); track entry[0]) {
          <dt>{{ entry[0] }}</dt>
          <dd>{{ entry[1] }}</dd>
        }
      </dl>
    }

    @if (rankings(); as r) {
      <h3>Rankings</h3>
      <table class="rankings">
        <thead>
          <tr>
            <th>#</th>
            @for (stage of r.stages; track stage) {
              <th>{{ stage }}</th>
            }
          </tr>
        </thead>
        <tbody>
          @for (row of r.rows; track $index) {
            <tr>
              <td>{{ $index + 1 }}</td>
              @for (cell of row; track $index) {
                <td>
                  <code>{{ cell }}</code>
                </td>
              }
            </tr>
          }
        </tbody>
      </table>
    }

    @if (metrics(); as m) {
      <h3>Metrics</h3>
      <table class="metrics">
        <thead>
          <tr>
            <th></th>
            @for (name of m.columns; track name) {
              <th>{{ name }}</th>
            }
          </tr>
        </thead>
        <tbody>
          @for (row of m.rows; track row.name) {
            <tr>
              <th>{{ row.name }}</th>
              @for (v of row.values; track $index) {
                <td>{{ v | percent: '1.1-1' }}</td>
              }
            </tr>
          }
        </tbody>
      </table>
    }

    @if (trace().length) {
      <h3>Tool calls</h3>
      <ol class="trace">
        @for (call of trace(); track $index) {
          <li>
            <code>{{ call.name }}</code>
            @if (call.decision) {
              <span class="badge" [attr.data-kind]="call.decision">{{ call.decision }}</span>
            }
            @if (call.error) {
              <span class="badge" data-kind="error">error</span>
            }
            <span class="args">{{ call.arguments }}</span>
          </li>
        }
      </ol>
    }

    <details>
      <summary>Raw JSON</summary>
      <pre>{{ result() | json }}</pre>
    </details>
  `,
  styles: `
    h3 {
      font-size: 1rem;
      margin: 12px 0 4px;
    }
    .answer {
      white-space: pre-wrap;
      margin: 0;
    }
    .badge {
      display: inline-block;
      padding: 1px 8px;
      margin-right: 6px;
      border-radius: 10px;
      font-size: 0.8rem;
      background: #eff2f5;
      color: #59636e;
    }
    .badge[data-kind='executed'],
    .badge[data-kind='ok'],
    .badge[data-kind='finished'],
    .badge[data-kind='answered'],
    .badge[data-kind='approved'] {
      background: #dafbe1;
      color: #1a7f37;
    }
    .badge[data-kind='blocked'],
    .badge[data-kind='error'],
    .badge[data-kind='rejected'] {
      background: #ffebe9;
      color: #cf222e;
    }
    .badge[data-kind='pending_approval'],
    .badge[data-kind='warn'] {
      background: #fff8c5;
      color: #9a6700;
    }
    blockquote {
      margin: 2px 0 8px;
      padding-left: 8px;
      border-left: 3px solid #d1d9e0;
      color: #59636e;
    }
    table {
      border-collapse: collapse;
      font-size: 0.85rem;
    }
    th,
    td {
      border: 1px solid #d1d9e0;
      padding: 4px 8px;
      text-align: left;
      vertical-align: top;
    }
    dl.report {
      display: grid;
      grid-template-columns: max-content 1fr;
      gap: 4px 12px;
      margin: 0;
    }
    dt {
      font-weight: 600;
    }
    dd {
      margin: 0;
      white-space: pre-wrap;
    }
    .trace li {
      margin-bottom: 4px;
    }
    .args {
      display: block;
      color: #59636e;
      font-family: ui-monospace, monospace;
      font-size: 0.8rem;
      word-break: break-all;
    }
    pre {
      overflow: auto;
    }
  `,
})
export class ResultView {
  readonly result = input.required<unknown>();

  private readonly obj = computed<Obj>(() => (isObj(this.result()) ? (this.result() as Obj) : {}));

  protected readonly status = computed(() =>
    typeof this.obj()['status'] === 'string' ? (this.obj()['status'] as string) : null,
  );
  protected readonly grounded = computed(() =>
    typeof this.obj()['grounded'] === 'boolean' ? (this.obj()['grounded'] as boolean) : null,
  );
  protected readonly answer = computed(() =>
    typeof this.obj()['answer'] === 'string' ? (this.obj()['answer'] as string) : null,
  );

  protected readonly citations = computed<Citation[]>(() => {
    const list = this.obj()['citations'];
    if (!Array.isArray(list)) return [];
    return list.filter(isObj).map((c) => ({
      where:
        c['file'] !== undefined
          ? `${c['file']}${c['line'] !== undefined ? `:${c['line']}` : ''}`
          : String(c['ref'] ?? c['source'] ?? ''),
      quote: String(c['quote'] ?? ''),
    }));
  });

  /** quarantined: [{ id, reasons }] (untrusted-content recipe). */
  protected readonly quarantined = computed(() => {
    const list = this.obj()['quarantined'];
    if (!Array.isArray(list)) return [];
    return list.filter(isObj).map((q) => ({
      id: String(q['id'] ?? '?'),
      reasons: Array.isArray(q['reasons']) ? q['reasons'].map(String) : [],
    }));
  });

  protected readonly unverifiedLinks = computed(() => {
    const list = this.obj()['unverified_links'];
    return Array.isArray(list) ? list.map(String) : [];
  });

  /** Scalar fields of a report object, nested objects flattened one level (e.g. customer_email.subject). */
  protected readonly report = computed<[string, string][]>(() => {
    const report = this.obj()['report'];
    if (!isObj(report)) return [];
    const out: [string, string][] = [];
    for (const [key, value] of Object.entries(report)) {
      if (isScalar(value)) out.push([key, String(value)]);
      else if (isObj(value)) {
        for (const [k, v] of Object.entries(value))
          out.push([`${key}.${k}`, isScalar(v) ? String(v) : JSON.stringify(v)]);
      } else out.push([key, JSON.stringify(value)]);
    }
    return out;
  });

  /** rankings: { stage: [id, ...] } -> one column per stage. */
  protected readonly rankings = computed(() => {
    const rankings = this.obj()['rankings'];
    if (!isObj(rankings)) return null;
    const stages = Object.keys(rankings).filter((k) => Array.isArray(rankings[k]));
    if (!stages.length) return null;
    const depth = Math.max(...stages.map((s) => (rankings[s] as unknown[]).length));
    const rows = Array.from({ length: depth }, (_, i) =>
      stages.map((s) => String((rankings[s] as unknown[])[i] ?? '')),
    );
    return { stages, rows };
  });

  /** stages: { stage: { metric: number } } -> one row per stage (retrieval evals). */
  protected readonly metrics = computed(() => {
    const stages = this.obj()['stages'];
    if (!isObj(stages)) return null;
    const names = Object.keys(stages).filter((k) => isObj(stages[k]));
    if (!names.length) return null;
    const columns = Object.keys(stages[names[0]!] as Obj);
    const rows = names.map((name) => ({
      name,
      values: columns.map((c) => Number((stages[name] as Obj)[c])),
    }));
    return { columns, rows };
  });

  protected readonly trace = computed<TraceEntry[]>(() => {
    const calls = this.obj()['tool_calls'];
    if (!Array.isArray(calls)) return [];
    return calls.filter(isObj).map((c) => ({
      name: String(c['name'] ?? '?'),
      arguments: JSON.stringify(c['arguments'] ?? {}),
      decision: typeof c['decision'] === 'string' ? (c['decision'] as string) : null,
      error: isObj(c['result']) && 'error' in (c['result'] as Obj),
    }));
  });
}
