import { TestBed } from '@angular/core/testing';
import { ResultView } from './result-view';

function render(result: unknown): HTMLElement {
  const fixture = TestBed.createComponent(ResultView);
  fixture.componentRef.setInput('result', result);
  fixture.detectChanges();
  return fixture.nativeElement as HTMLElement;
}

describe('ResultView', () => {
  it('shows answer, status and citations', () => {
    const el = render({
      status: 'answered',
      grounded: true,
      answer: 'At 03:47 UTC.',
      citations: [
        { file: 'notes.md', line: 31, quote: 'moved to 03:47 UTC' },
        { source: 'web', ref: 'https://gov.example/x', quote: 'template 2.1' },
      ],
    });
    expect(el.querySelector('.answer')?.textContent).toBe('At 03:47 UTC.');
    expect([...el.querySelectorAll('.badge')].map((b) => b.textContent?.trim())).toEqual([
      'answered',
      'grounded',
    ]);
    const items = [...el.querySelectorAll('.citations li code')].map((c) => c.textContent);
    expect(items).toEqual(['notes.md:31', 'https://gov.example/x']);
  });

  it('renders rankings as one column per stage', () => {
    const el = render({ rankings: { bm25: ['a', 'b'], hybrid: ['b'] } });
    expect([...el.querySelectorAll('.rankings th')].map((t) => t.textContent)).toEqual([
      '#',
      'bm25',
      'hybrid',
    ]);
    expect(el.querySelectorAll('.rankings tbody tr').length).toBe(2);
  });

  it('renders stage metrics and the tool-call trace with decisions', () => {
    const el = render({
      stages: { bm25: { recall: 0.5, mrr: 0.25 } },
      tool_calls: [
        {
          name: 'issue_refund',
          arguments: { amount: 500 },
          result: { error: 'needs approval' },
          decision: 'pending_approval',
        },
        { name: 'read_file', arguments: { path: 'a.md' }, result: {}, decision: 'executed' },
      ],
    });
    expect(el.querySelector('.metrics td')?.textContent).toContain('50.0%');
    const badges = [...el.querySelectorAll('.trace .badge')].map((b) => b.textContent);
    expect(badges).toEqual(['pending_approval', 'error', 'executed']);
  });

  it('always offers the raw JSON', () => {
    expect(render({ valid: true }).querySelector('details pre')?.textContent).toContain(
      '"valid": true',
    );
  });

  it('lists quarantined sources with their reasons and blocked links', () => {
    const el = render({
      status: 'blocked_output',
      quarantined: [{ id: 'forum-77', reasons: ['pattern:ignore-instructions', 'screen'] }],
      unverified_links: ['help@evil.example'],
    });
    expect(
      [...el.querySelectorAll('.quarantine .badge')].map((b) => b.textContent?.trim()),
    ).toEqual(['pattern:ignore-instructions', 'screen']);
    expect(el.textContent).toContain('help@evil.example');
  });
});
