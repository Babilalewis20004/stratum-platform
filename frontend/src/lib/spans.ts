/**
 * Span annotation helpers. Offsets are UTF-16 code units, end exclusive, exactly as the
 * labelling service validates them (and as JavaScript strings index), so what the labeller
 * selects is what the server checks.
 */
import type { Span } from "../api/labelling";

export interface Segment {
  start: number;
  end: number;
  /** The span this piece belongs to, or null for unlabelled text. */
  span: Span | null;
}

/** Splits the text into consecutive pieces, labelled or not, covering all of it. Spans must not overlap. */
export function segments(text: string, spans: readonly Span[]): Segment[] {
  const sorted = [...spans].sort((a, b) => a.start - b.start || a.end - b.end);
  const out: Segment[] = [];
  let at = 0;
  for (const s of sorted) {
    if (s.start > at) out.push({ start: at, end: s.start, span: null });
    out.push({ start: s.start, end: s.end, span: s });
    at = s.end;
  }
  if (at < text.length) out.push({ start: at, end: text.length, span: null });
  return out;
}

function splitsSurrogate(text: string, offset: number): boolean {
  if (offset <= 0 || offset >= text.length) return false;
  const before = text.charCodeAt(offset - 1);
  const after = text.charCodeAt(offset);
  return before >= 0xd800 && before <= 0xdbff && after >= 0xdc00 && after <= 0xdfff;
}

/**
 * Narrows a selection to exclude surrounding whitespace, so a sloppy drag still labels just the
 * word. Returns null if nothing but whitespace was selected.
 */
export function trimSelection(text: string, start: number, end: number): { start: number; end: number } | null {
  let s = Math.max(0, Math.min(start, end));
  let e = Math.min(text.length, Math.max(start, end));
  while (s < e && /\s/.test(text[s]!)) s++;
  while (e > s && /\s/.test(text[e - 1]!)) e--;
  return s < e ? { start: s, end: e } : null;
}

export type AddResult = { ok: true; spans: Span[] } | { ok: false; reason: string };

/** Adds a span, refusing what the server would refuse: empty, outside the text, splitting a character, overlapping. */
export function addSpan(text: string, spans: readonly Span[], span: Span): AddResult {
  if (!(span.start >= 0 && span.end <= text.length && span.start < span.end)) {
    return { ok: false, reason: "Select some text first." };
  }
  if (splitsSurrogate(text, span.start) || splitsSurrogate(text, span.end)) {
    return { ok: false, reason: "That selection splits a character in two." };
  }
  const clash = spans.find((s) => span.start < s.end && s.start < span.end);
  if (clash) {
    return { ok: false, reason: `That overlaps "${text.slice(clash.start, clash.end)}" (${clash.label}); remove it first.` };
  }
  return { ok: true, spans: [...spans, span].sort((a, b) => a.start - b.start || a.end - b.end) };
}

export function removeSpan(spans: readonly Span[], span: Span): Span[] {
  return spans.filter((s) => !(s.start === span.start && s.end === span.end));
}
