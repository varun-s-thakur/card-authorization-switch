import axe from "axe-core";
import { expect } from "vitest";

/** jsdom does not lay out, so it cannot judge colours: tokens.test.ts and the real browser do. */
export async function expectNoAxeViolations() {
  const { violations } = await axe.run(document, { rules: { "color-contrast": { enabled: false } } });
  expect(violations).toEqual([]);
}
