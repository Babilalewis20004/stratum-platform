import { describe, expect, it } from "vitest";
import { addSpan, removeSpan, segments, trimSelection } from "./spans";

const TEXT = "Ada Lovelace met Babbage in London.";

describe("segments", () => {
  it("covers the whole text, in order, labelled pieces and gaps alike", () => {
    const spans = [
      { start: 28, end: 34, label: "LOC" },
      { start: 0, end: 12, label: "PER" },
    ];
    const pieces = segments(TEXT, spans);
    expect(pieces.map((p) => [p.start, p.end, p.span?.label ?? null])).toEqual([
      [0, 12, "PER"],
      [12, 28, null],
      [28, 34, "LOC"],
      [34, 35, null],
    ]);
    expect(pieces.map((p) => TEXT.slice(p.start, p.end)).join("")).toBe(TEXT);
  });

  it("is one unlabelled piece when there are no spans, and nothing for empty text", () => {
    expect(segments(TEXT, [])).toEqual([{ start: 0, end: TEXT.length, span: null }]);
    expect(segments("", [])).toEqual([]);
  });
});

describe("trimSelection", () => {
  it("drops surrounding whitespace and accepts a backwards drag", () => {
    expect(trimSelection(TEXT, 12, 3)).toEqual({ start: 4, end: 12 });
    expect(trimSelection(TEXT, 16, 25)).toEqual({ start: 17, end: 24 });
  });

  it("is null for whitespace only or an empty selection", () => {
    expect(trimSelection(TEXT, 3, 4)).toBeNull();
    expect(trimSelection(TEXT, 5, 5)).toBeNull();
  });
});

describe("addSpan", () => {
  it("adds and keeps spans sorted", () => {
    const first = addSpan(TEXT, [], { start: 28, end: 34, label: "LOC" });
    expect(first.ok).toBe(true);
    const second = addSpan(TEXT, first.ok ? first.spans : [], { start: 0, end: 12, label: "PER" });
    expect(second).toEqual({
      ok: true,
      spans: [
        { start: 0, end: 12, label: "PER" },
        { start: 28, end: 34, label: "LOC" },
      ],
    });
  });

  it("refuses an overlap but allows touching spans", () => {
    const spans = [{ start: 0, end: 12, label: "PER" }];
    const overlap = addSpan(TEXT, spans, { start: 4, end: 16, label: "PER" });
    expect(overlap.ok).toBe(false);
    expect(!overlap.ok && overlap.reason).toContain("Ada Lovelace");
    expect(addSpan(TEXT, spans, { start: 12, end: 16, label: "PER" }).ok).toBe(true);
  });

  it("refuses spans outside the text or empty", () => {
    expect(addSpan(TEXT, [], { start: 30, end: 40, label: "LOC" }).ok).toBe(false);
    expect(addSpan(TEXT, [], { start: 5, end: 5, label: "LOC" }).ok).toBe(false);
  });

  it("refuses to split a surrogate pair, as the server does", () => {
    const text = "hi \u{1F600} there"; // the emoji is two UTF-16 code units, at 3 and 4
    expect(text.length).toBe(11);
    expect(addSpan(text, [], { start: 4, end: 9, label: "X" }).ok).toBe(false);
    expect(addSpan(text, [], { start: 0, end: 4, label: "X" }).ok).toBe(false);
    expect(addSpan(text, [], { start: 3, end: 5, label: "X" }).ok).toBe(true);
  });
});

describe("removeSpan", () => {
  it("removes by position", () => {
    const spans = [
      { start: 0, end: 12, label: "PER" },
      { start: 28, end: 34, label: "LOC" },
    ];
    expect(removeSpan(spans, { start: 0, end: 12, label: "PER" })).toEqual([{ start: 28, end: 34, label: "LOC" }]);
  });
});
