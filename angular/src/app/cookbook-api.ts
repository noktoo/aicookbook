import { HttpClient } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import { Observable } from 'rxjs';

/** One recipe as listed by GET /api/recipes (see docs/porting-guide.md, section 5). */
export interface RecipeInfo {
  id: string;
  title: string;
  input_example: Record<string, unknown>;
  /** True if POST /api/recipes/{id}/stream sends the answer as Server-Sent Events. */
  streams?: boolean;
}

/** One Server-Sent Event of a streaming run. */
export type StreamEvent =
  | { type: 'delta'; text: string }
  | { type: 'done'; result: unknown }
  | { type: 'error'; error: string };

/** Parses one SSE block ("event: x\ndata: {...}") into a StreamEvent. */
export function parseSseBlock(block: string): StreamEvent | null {
  let event = 'message';
  const data: string[] = [];
  for (const line of block.split('\n')) {
    if (line.startsWith('event:')) event = line.slice(6).trim();
    else if (line.startsWith('data:')) data.push(line.slice(5).trimStart());
  }
  if (!data.length) return null;
  const payload = JSON.parse(data.join('\n')) as Record<string, unknown>;
  if (event === 'delta') return { type: 'delta', text: String(payload['text'] ?? '') };
  if (event === 'done') return { type: 'done', result: payload['result'] };
  if (event === 'error')
    return { type: 'error', error: String(payload['error'] ?? 'stream error') };
  return null;
}

/**
 * Client for the cookbook HTTP contract. The browser never calls an LLM provider:
 * API keys stay on the backend (TypeScript server today, any language later).
 */
@Injectable({ providedIn: 'root' })
export class CookbookApi {
  private readonly http = inject(HttpClient);

  listRecipes(): Observable<RecipeInfo[]> {
    return this.http.get<RecipeInfo[]>('/api/recipes');
  }

  run(id: string, input: Record<string, unknown>): Observable<unknown> {
    return this.http.post<unknown>(`/api/recipes/${encodeURIComponent(id)}/run`, input);
  }

  /**
   * Streams a run as Server-Sent Events. fetch instead of EventSource, because EventSource cannot POST a body.
   * Unsubscribing aborts the request, and the server then stops the upstream LLM call.
   */
  stream(id: string, input: Record<string, unknown>): Observable<StreamEvent> {
    return new Observable<StreamEvent>((subscriber) => {
      const abort = new AbortController();
      (async () => {
        const response = await fetch(`/api/recipes/${encodeURIComponent(id)}/stream`, {
          method: 'POST',
          headers: { 'content-type': 'application/json', accept: 'text/event-stream' },
          body: JSON.stringify(input),
          signal: abort.signal,
        });
        if (!response.ok || !response.body) {
          const body = (await response.json().catch(() => null)) as { error?: string } | null;
          throw new Error(body?.error ?? `HTTP ${response.status}`);
        }
        const reader = response.body.pipeThrough(new TextDecoderStream()).getReader();
        let buffer = '';
        for (;;) {
          const { value, done } = await reader.read();
          if (done) break;
          buffer += value;
          let end: number;
          while ((end = buffer.indexOf('\n\n')) >= 0) {
            const event = parseSseBlock(buffer.slice(0, end));
            buffer = buffer.slice(end + 2);
            if (event) subscriber.next(event);
          }
        }
        subscriber.complete();
      })().catch((error: unknown) => {
        if (!abort.signal.aborted) subscriber.error(error);
      });
      return () => abort.abort();
    });
  }
}
