// SPDX-License-Identifier: GPL-3.0-or-later

import { describe, expect, it } from "vitest";
import type { Assignment, NetworkProfile, Source, SourceCookie } from "../api/types";
import {
  cookieDomains,
  cookieExpiry,
  cookieFlags,
  countOf,
  headerNames,
  listNames,
  sharedJarSources,
  skipReasonLabel,
} from "./cookies";

describe("cookie helpers", () => {
  it("shows a cookie without an expiry as a session cookie", () => {
    expect(cookieExpiry({})).toBe("Session");
    expect(cookieExpiry({ expiresAt: "2030-06-01T00:00:00Z" })).not.toBe("Session");
  });

  it("lists the flags in a fixed order", () => {
    const cookie: SourceCookie = { name: "a", secure: true, httpOnly: true, hostOnly: true, sameSite: "Lax" };
    expect(cookieFlags(cookie)).toEqual(["Secure", "HttpOnly", "Host only", "SameSite Lax"]);
    expect(cookieFlags({ name: "b" })).toEqual([]);
  });

  it("finds the distinct domains, sorted", () => {
    const cookies: SourceCookie[] = [
      { name: "a", domain: "b.example.com" },
      { name: "b", domain: "a.example.com" },
      { name: "c", domain: "b.example.com" },
      { name: "d" },
    ];
    expect(cookieDomains(cookies)).toEqual(["a.example.com", "b.example.com"]);
  });

  it("reads the names a header would import, and counts entries without one", () => {
    expect(headerNames("session-example=made-up-1; theme=made-up-2; made-up-3")).toEqual({
      names: ["session-example", "theme"],
      unreadable: 1,
    });
  });

  it("never returns a value in the names", () => {
    expect(headerNames("session-example=made-up-secret").names.join(",")).not.toContain("made-up-secret");
  });

  // Each row is read the way the service reads it.
  it.each([
    ["a Cookie: prefix", "Cookie: a=1; b=2", ["a", "b"], 0],
    ["a prefix in any case", "  cOOKIE:a=1", ["a"], 0],
    ["a colon in a name", "ns:id=1", ["ns:id"], 0],
    ["separators and non-ASCII in names", 'a,b=1; "q"=1; é=1; a b=1', [], 4],
    ["a non-ASCII value", "a=é", [], 1],
    ["lines without a semicolon", "a=1\nb=2", [], 1],
    ["a name and value of 4096 characters", `a=${"v".repeat(4095)}`, ["a"], 0],
    ["a name and value over the limit", `a=${"v".repeat(4096)}`, [], 1],
    ["a repeated name", "a=1; a=2", ["a"], 0],
    ["spaces, = in a value and a quoted value", ' a = x=y ; q="v" ', ["a", "q"], 0],
    ["an empty name and a bare value", "=1; made-up", [], 2],
  ])("splits %s like the service", (_, text, names, unreadable) => {
    expect(headerNames(text)).toEqual({ names, unreadable });
  });

  it("ignores empty entries in header text", () => {
    expect(headerNames(" ; ;a=made-up-1;")).toEqual({ names: ["a"], unreadable: 0 });
  });

  it("gives skip reasons and counts in words", () => {
    expect(skipReasonLabel("COOKIE_SKIP_REASON_EXPIRED")).toBe("already expired");
    expect(skipReasonLabel(undefined)).toBe("other reason");
    expect(countOf(1, "cookie")).toBe("1 cookie");
    expect(countOf(2, "cookie")).toBe("2 cookies");
    expect(countOf(0, "entry", "entries")).toBe("0 entries");
    expect(countOf(1, "entry", "entries")).toBe("1 entry");
  });
});

describe("listNames", () => {
  it("lists ten names and counts the rest", () => {
    const names = Array.from({ length: 13 }, (_, i) => `n${i + 1}`);
    expect(listNames(names.slice(0, 10))).toBe("n1, n2, n3, n4, n5, n6, n7, n8, n9, n10");
    expect(listNames(names)).toBe("n1, n2, n3, n4, n5, n6, n7, n8, n9, n10 and 3 more");
  });
});

describe("sharedJarSources", () => {
  const sources: Source[] = [
    { id: "1", name: "Alpha Source" },
    { id: "2", name: "Beta Source", lang: "fr" },
    { id: "3", name: "Gamma Source" },
    { id: "4", name: "Delta Source" },
    { id: "5", name: "Epsilon Source" },
  ];
  const profiles: NetworkProfile[] = [
    { id: "shared", name: "Shared", sharedCookieJar: "jar-one" },
    { id: "plain", name: "Plain" },
    { id: "other", name: "Other", sharedCookieJar: "jar-two" },
  ];
  const assignments: Assignment[] = [
    { sourceId: "1", effective: "PROFILE_ORIGIN_ASSIGNED", profileId: "shared", effectiveProfileId: "shared" },
    { sourceId: "2", effective: "PROFILE_ORIGIN_DEFAULT", effectiveProfileId: "shared" },
    { sourceId: "3", effective: "PROFILE_ORIGIN_ASSIGNED", profileId: "other", effectiveProfileId: "other" },
    { sourceId: "4", effective: "PROFILE_ORIGIN_PUSHED", pushedProfileName: "Pushed" },
    { sourceId: "5", effective: "PROFILE_ORIGIN_NONE" },
  ];

  it("lists the other sources on the same jar, and counts pushed profiles it can't read", () => {
    expect(sharedJarSources({ jar: "jar-one", self: "1", sources, assignments, profiles })).toEqual({
      names: ["Beta Source (fr)"],
      unchecked: ["Delta Source"],
    });
  });

  it("is empty for a source with its own jar", () => {
    expect(sharedJarSources({ jar: "", self: "1", sources, assignments, profiles })).toEqual({
      names: [],
      unchecked: [],
    });
  });
});
