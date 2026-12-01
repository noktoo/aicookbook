// Small, deterministic text helpers shared by retrieval and the hash embedder (same rules in every language).

/** Lowercase, split on anything that is not an ASCII letter or digit, drop empty pieces. */
export function tokenize(text: string): string[] {
  return text
    .toLowerCase()
    .split(/[^a-z0-9]+/)
    .filter((t) => t.length > 0);
}

export function fnv1a32(text: string): number {
  let h = 0x811c9dc5;
  for (const byte of new TextEncoder().encode(text)) {
    h ^= byte;
    h = Math.imul(h, 0x01000193) >>> 0;
  }
  return h >>> 0;
}

/** Half-up rounding to 4 decimals, identical in all languages. */
export const round4 = (value: number): number => Math.floor(value * 10000 + 0.5) / 10000;
