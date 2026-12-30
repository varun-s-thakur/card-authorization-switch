import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { describe, expect, it } from "vitest";

const css = readFileSync(resolve(process.cwd(), "src/styles/tokens.css"), "utf8");
const [light = "", dark = ""] = css.split("@media (prefers-color-scheme: dark)");

function colour(theme: string, name: string): string {
  const found = new RegExp(`--colour-${name}: (#[0-9a-f]{6});`).exec(theme)?.[1];
  if (found === undefined) {
    throw new Error(`No colour ${name}`);
  }
  return found;
}

// The relative luminance and contrast ratio of WCAG 2.
function luminance(hex: string): number {
  const [red = 0, green = 0, blue = 0] = [1, 3, 5].map((start) => {
    const channel = Number.parseInt(hex.slice(start, start + 2), 16) / 255;
    return channel <= 0.04045 ? channel / 12.92 : ((channel + 0.055) / 1.055) ** 2.4;
  });
  return 0.2126 * red + 0.7152 * green + 0.0722 * blue;
}

function contrast(one: string, other: string): number {
  const [high = 0, low = 0] = [luminance(one), luminance(other)].sort((a, b) => b - a);
  return (high + 0.05) / (low + 0.05);
}

describe.each([
  ["light", light],
  ["dark", dark],
])("the %s colours", (_, theme) => {
  it.each(["text", "muted", "link", "good", "warn", "bad"])("%s is readable on both backgrounds", (name) => {
    for (const background of ["background", "surface"]) {
      expect(contrast(colour(theme, name), colour(theme, background))).toBeGreaterThanOrEqual(4.5);
    }
  });
});
