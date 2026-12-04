/**
 * Money is integer minor units (pence, cents, yen) end to end. Conversion to and from the
 * human "major unit" string uses string/BigInt arithmetic only, never floating point,
 * so 0.1 + 0.2 problems cannot occur. The number of decimals per currency comes from
 * the platform's ISO 4217 data via Intl (GBP 2, JPY 0, ...).
 */

const exponentCache = new Map<string, number>();

export function currencyExponent(currency: string): number {
  let e = exponentCache.get(currency);
  if (e === undefined) {
    e = new Intl.NumberFormat("en", { style: "currency", currency }).resolvedOptions().maximumFractionDigits ?? 2;
    exponentCache.set(currency, e);
  }
  return e;
}

/** Converts minor units to an exact decimal string, e.g. (123456, "GBP") -> "1234.56". */
export function minorToDecimalString(minor: number | bigint, currency: string): string {
  const e = currencyExponent(currency);
  const n = BigInt(minor);
  const negative = n < 0n;
  const abs = negative ? -n : n;
  const base = 10n ** BigInt(e);
  const whole = abs / base;
  const fraction = (abs % base).toString().padStart(e, "0");
  return `${negative ? "-" : ""}${whole}${e > 0 ? `.${fraction}` : ""}`;
}

/** Formats minor units for display, e.g. (123456, "GBP") -> "£1,234.56". */
export function formatMoney(minor: number | bigint, currency: string, locale = "en-GB"): string {
  const e = currencyExponent(currency);
  // Intl formats decimal *strings* exactly (no float conversion).
  const formatter = new Intl.NumberFormat(locale, {
    style: "currency",
    currency,
    minimumFractionDigits: e,
    maximumFractionDigits: e,
  });
  return formatter.format(minorToDecimalString(minor, currency) as unknown as number);
}

export type ParseResult = { ok: true; minor: bigint } | { ok: false; error: string };

/**
 * Parses a user-typed amount in major units ("1,234.5") into minor units. Rejects more
 * decimals than the currency allows rather than silently rounding.
 */
export function parseMoney(input: string, currency: string): ParseResult {
  const e = currencyExponent(currency);
  const cleaned = input.trim().replace(/,/g, "");
  const match = /^(\d{1,15})(?:\.(\d+))?$/.exec(cleaned);
  if (!match) {
    return { ok: false, error: "Enter a positive amount, e.g. 12.50" };
  }
  const [, whole = "0", fraction = ""] = match;
  if (fraction.length > e) {
    return {
      ok: false,
      error: e === 0 ? `${currency} has no minor units` : `${currency} allows at most ${e} decimal places`,
    };
  }
  const minor = BigInt(whole) * 10n ** BigInt(e) + BigInt(fraction.padEnd(e, "0") || "0");
  return { ok: true, minor };
}

/** The API carries int64 as JSON numbers; refuse anything a JS number can't represent exactly. */
export function toApiAmount(minor: bigint): number {
  if (minor > BigInt(Number.MAX_SAFE_INTEGER)) {
    throw new RangeError("amount too large");
  }
  return Number(minor);
}
