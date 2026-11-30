import { HttpClient } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import { Observable } from 'rxjs';

/** One recipe as listed by GET /api/recipes (see docs/porting-guide.md, section 5). */
export interface RecipeInfo {
  id: string;
  title: string;
  input_example: Record<string, unknown>;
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
}
