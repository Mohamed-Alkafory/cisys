/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

import { describe, expect, it } from "vitest";
import { relativeTime } from "./PublicStats";

const NOW = Date.parse("2026-12-18T12:00:00Z");
const ago = (seconds) => new Date(NOW - seconds * 1000).toISOString();

describe("relativeTime", () => {
  it("uses the largest whole unit of s, m, h and d", () => {
    expect(relativeTime(ago(42), NOW)).toBe("42s");
    expect(relativeTime(ago(7 * 60 + 30), NOW)).toBe("7m");
    expect(relativeTime(ago(3 * 3600 + 59 * 60), NOW)).toBe("3h");
    expect(relativeTime(ago(45 * 86400), NOW)).toBe("45d");
  });

  it("says Never without a build and 0s for a time just ahead", () => {
    expect(relativeTime(null, NOW)).toBe("Never");
    expect(relativeTime(ago(-5), NOW)).toBe("0s");
  });
});
