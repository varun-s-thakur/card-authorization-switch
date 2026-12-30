// ISO 4217 numeric code: its letters and the digits after the point. A short list on purpose (design 45).
const CURRENCIES: ReadonlyMap<string, { code: string; decimals: number }> = new Map([
  ["036", { code: "AUD", decimals: 2 }],
  ["048", { code: "BHD", decimals: 3 }],
  ["356", { code: "INR", decimals: 2 }],
  ["392", { code: "JPY", decimals: 0 }],
  ["410", { code: "KRW", decimals: 0 }],
  ["414", { code: "KWD", decimals: 3 }],
  ["756", { code: "CHF", decimals: 2 }],
  ["826", { code: "GBP", decimals: 2 }],
  ["840", { code: "USD", decimals: 2 }],
  ["978", { code: "EUR", decimals: 2 }],
]);

/** Works on the digits, so that no amount passes through a fraction. */
export function formatAmount(minorUnits: number, currency: string): string {
  const known = CURRENCIES.get(currency);
  if (known === undefined) {
    return `${minorUnits} minor units, currency ${currency}`;
  }
  const digits = String(minorUnits).padStart(known.decimals + 1, "0");
  const point = digits.length - known.decimals;
  const number = known.decimals === 0 ? digits : `${digits.slice(0, point)}.${digits.slice(point)}`;
  return `${number} ${known.code}`;
}
