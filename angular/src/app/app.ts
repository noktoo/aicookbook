import { HttpErrorResponse } from '@angular/common/http';
import { Component, computed, inject, signal } from '@angular/core';
import { JsonPipe } from '@angular/common';
import { CookbookApi, RecipeInfo } from './cookbook-api';

@Component({
  selector: 'app-root',
  imports: [JsonPipe],
  templateUrl: './app.html',
  styleUrl: './app.css',
})
export class App {
  private readonly api = inject(CookbookApi);

  protected readonly recipes = signal<RecipeInfo[]>([]);
  protected readonly selectedId = signal<string | null>(null);
  protected readonly inputText = signal('');
  protected readonly running = signal(false);
  protected readonly result = signal<unknown>(null);
  protected readonly error = signal<string | null>(null);

  protected readonly selected = computed(() => this.recipes().find((r) => r.id === this.selectedId()) ?? null);

  constructor() {
    this.api.listRecipes().subscribe({
      next: (recipes) => {
        this.recipes.set(recipes);
        if (recipes[0]) this.select(recipes[0]);
      },
      error: (err: HttpErrorResponse) => this.error.set(`Backend not reachable: ${err.message}`),
    });
  }

  protected select(recipe: RecipeInfo): void {
    this.selectedId.set(recipe.id);
    this.inputText.set(JSON.stringify(recipe.input_example, null, 2));
    this.result.set(null);
    this.error.set(null);
  }

  protected run(): void {
    const recipe = this.selected();
    if (!recipe) return;

    let input: Record<string, unknown>;
    try {
      input = JSON.parse(this.inputText()) as Record<string, unknown>;
    } catch {
      this.error.set('Input is not valid JSON.');
      return;
    }

    this.running.set(true);
    this.error.set(null);
    this.result.set(null);
    this.api.run(recipe.id, input).subscribe({
      next: (result) => {
        this.result.set(result);
        this.running.set(false);
      },
      error: (err: HttpErrorResponse) => {
        this.error.set((err.error as { error?: string } | null)?.error ?? err.message);
        this.running.set(false);
      },
    });
  }
}
