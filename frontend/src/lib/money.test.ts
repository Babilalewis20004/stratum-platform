import { describe, expect, it } from "vitest";
import { currencyExponent, formatMoney, minorToDecimalString, parseMoney, toApiAmount } from "./money";

describe("currencyExponent", () => {
  it("knows ISO 4217 minor units", () => {
    expect(currencyExponent("GBP")).toBe(2);
    expect(currencyExponent("JPY")).toBe(0);
  });
});

describe("minorToDecimalString", () => {
  it("is exact for values that break floating point", () => {
    expect(minorToDecimalString(30, "GBP")).toBe("0.30"); // 0.1 + 0.2 territory
    expect(minorToDecimalString(123456, "GBP")).toBe("1234.56");
    expect(minorToDecimalString(-5, "GBP")).toBe("-0.05");
    expect(minorToDecimalString(1500, "JPY")).toBe("1500");
    expect(minorToDecimalString(9007199254740993n, "GBP")).toBe("90071992547409.93");
  });
});

describe("formatMoney", () => {
  it("formats with symbol and grouping", () => {
    expect(formatMoney(123456, "GBP")).toBe("£1,234.56");
    expect(formatMoney(-250, "GBP")).toBe("-£2.50");
    expect(formatMoney(1500, "JPY")).toBe("JP¥1,500");
  });
});

describe("parseMoney", () => {
  it("parses major units to minor units without floats", () => {
    expect(parseMoney("12.5", "GBP")).toEqual({ ok: true, minor: 1250n });
    expect(parseMoney("0.29", "GBP")).toEqual({ ok: true, minor: 29n });
    expect(parseMoney("1,234.56", "GBP")).toEqual({ ok: true, minor: 123456n });
    expect(parseMoney("1500", "JPY")).toEqual({ ok: true, minor: 1500n });
  });

  it("rejects too many decimals instead of rounding", () => {
    expect(parseMoney("1.005", "GBP").ok).toBe(false);
    expect(parseMoney("1.5", "JPY").ok).toBe(false);
  });

  it("rejects junk and negatives", () => {
    for (const bad of ["", "abc", "-1", "1e3", "1.2.3", " . "]) {
      expect(parseMoney(bad, "GBP").ok, bad).toBe(false);
    }
  });
});

describe("toApiAmount", () => {
  it("refuses values beyond Number.MAX_SAFE_INTEGER", () => {
    expect(toApiAmount(42n)).toBe(42);
    expect(() => toApiAmount(2n ** 60n)).toThrow(RangeError);
  });
});
