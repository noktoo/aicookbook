import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { App } from './app';

const RECIPES = [
  { id: '03-parallelization', title: '03 · Parallelization (guardrails)', input_example: { user_input: 'Schedule a meeting' } },
];

describe('App', () => {
  let http: HttpTestingController;

  beforeEach(async () => {
    await TestBed.configureTestingModule({
      imports: [App],
      providers: [provideHttpClient(), provideHttpClientTesting()],
    }).compileComponents();
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => http.verify());

  it('lists recipes and prefills the example input', async () => {
    const fixture = TestBed.createComponent(App);
    http.expectOne('/api/recipes').flush(RECIPES);
    await fixture.whenStable();

    const el = fixture.nativeElement as HTMLElement;
    expect(el.querySelector('nav button')?.textContent).toContain('03 · Parallelization');
    expect((el.querySelector('textarea') as HTMLTextAreaElement).value).toContain('Schedule a meeting');
  });

  it('runs the selected recipe and shows the result', async () => {
    const fixture = TestBed.createComponent(App);
    http.expectOne('/api/recipes').flush(RECIPES);
    await fixture.whenStable();

    (fixture.nativeElement.querySelector('button.primary') as HTMLButtonElement).click();
    const req = http.expectOne('/api/recipes/03-parallelization/run');
    expect(req.request.method).toBe('POST');
    expect(req.request.body).toEqual({ user_input: 'Schedule a meeting' });
    req.flush({ valid: true });
    await fixture.whenStable();

    expect((fixture.nativeElement as HTMLElement).querySelector('pre')?.textContent).toContain('"valid": true');
  });

  it('shows the backend error message', async () => {
    const fixture = TestBed.createComponent(App);
    http.expectOne('/api/recipes').flush(RECIPES);
    await fixture.whenStable();

    (fixture.nativeElement.querySelector('button.primary') as HTMLButtonElement).click();
    http.expectOne('/api/recipes/03-parallelization/run').flush({ error: 'stop_reason=refusal' }, { status: 502, statusText: 'Bad Gateway' });
    await fixture.whenStable();

    expect((fixture.nativeElement as HTMLElement).querySelector('.error')?.textContent).toContain('stop_reason=refusal');
  });
});
