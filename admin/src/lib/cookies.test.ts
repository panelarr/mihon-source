// SPDX-License-Identifier: GPL-3.0-or-later

import { describe, expect, it } from "vitest";
import type { Assignment, NetworkProfile, Source, SourceCookie } from "../api/types";
import {
  cookieDomains,
  cookieExpiry,
  cookieFlags,
  countOf,
  headerNames,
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
      unnamed: 1,
    });
  });

  it("never returns a value in the names", () => {
    expect(headerNames("session-example=made-up-secret").names.join(",")).not.toContain("made-up-secret");
  });

  it("counts an entry whose name has a space or a colon as unnamed", () => {
    expect(headerNames("Cookie: a=made-up-1")).toEqual({ names: [], unnamed: 1 });
  });

  it("ignores empty entries in header text", () => {
    expect(headerNames(" ; ;a=made-up-1;")).toEqual({ names: ["a"], unnamed: 0 });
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

describe("sharedJarSources", () => {
  const sources: Source[] = [
    { id: "1", name: "Alpha Source" },
    { id: "2", name: "Beta Source" },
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
      names: ["Beta Source"],
      unchecked: 1,
    });
  });

  it("is empty for a source with its own jar", () => {
    expect(sharedJarSources({ jar: "", self: "1", sources, assignments, profiles })).toEqual({
      names: [],
      unchecked: 0,
    });
  });
});
