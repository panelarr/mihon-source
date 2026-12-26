// SPDX-License-Identifier: GPL-3.0-or-later

import type { Assignment, NetworkProfile, Source, SourceCookie } from "../api/types";
import { formatDate } from "./format";

/** The import formats the service reads, in the order the form offers them. */
export const cookieFormats = [
  { value: "COOKIE_FORMAT_NETSCAPE", label: "cookies.txt (Netscape)" },
  { value: "COOKIE_FORMAT_JSON", label: "JSON export" },
  { value: "COOKIE_FORMAT_HEADER", label: "Header text (name=value; …)" },
] as const;

export type CookieFormat = (typeof cookieFormats)[number]["value"];

/** "1 cookie", "2 cookies". */
export function countOf(count: number, noun: string, plural = `${noun}s`): string {
  return `${count} ${count === 1 ? noun : plural}`;
}

/** When a cookie expires, or "Session" for a cookie without an expiry. */
export function cookieExpiry(cookie: Pick<SourceCookie, "expiresAt">): string {
  return cookie.expiresAt ? formatDate(cookie.expiresAt) : "Session";
}

/** The flags a cookie carries, in a fixed order. */
export function cookieFlags(cookie: SourceCookie): string[] {
  const flags: string[] = [];
  if (cookie.secure) flags.push("Secure");
  if (cookie.httpOnly) flags.push("HttpOnly");
  if (cookie.hostOnly) flags.push("Host only");
  if (cookie.sameSite) flags.push(`SameSite ${cookie.sameSite}`);
  return flags;
}

/** The distinct cookie domains, sorted, for the "one domain" choice. */
export function cookieDomains(cookies: SourceCookie[]): string[] {
  return [...new Set(cookies.map((cookie) => cookie.domain ?? "").filter(Boolean))].sort();
}

const skipReasons: Record<string, string> = {
  COOKIE_SKIP_REASON_INVALID: "not readable as a cookie",
  COOKIE_SKIP_REASON_EXPIRED: "already expired",
  COOKIE_SKIP_REASON_OTHER_SITE: "for a site this source doesn't use",
};

/** Why an entry was skipped, in words. */
export function skipReasonLabel(reason: string | undefined): string {
  return (reason && skipReasons[reason]) || "other reason";
}

export type HeaderPreview = {
  /** The cookie names the text would import, in order. */
  names: string[];
  /** Entries with no usable name, for example a bare value. They are not imported. */
  unnamed: number;
};

const validName = /^[^\s=:;]+$/;

/**
 * The names a `name=value; name=value` header would import, read before anything is sent.
 * Values are never shown. An entry without a name is counted apart, so a bare secret pasted
 * by mistake shows up as an unnamed entry rather than as a name.
 */
export function headerNames(text: string): HeaderPreview {
  const preview: HeaderPreview = { names: [], unnamed: 0 };
  for (const part of text.split(";")) {
    const entry = part.trim();
    if (!entry) continue;
    const equals = entry.indexOf("=");
    const name = equals > 0 ? entry.slice(0, equals).trim() : "";
    if (validName.test(name)) preview.names.push(name);
    else preview.unnamed += 1;
  }
  return preview;
}

export type SharedJar = {
  /** The other installed sources whose profile uses this jar. */
  names: string[];
  /** Sources on a profile a host pushed. The service doesn't list that profile's jar, so they can't be checked. */
  unchecked: number;
};

/** The other sources on `jar`, from the profiles and the assignments. */
export function sharedJarSources(options: {
  jar: string;
  self: string;
  sources: Source[];
  assignments: Assignment[];
  profiles: NetworkProfile[];
}): SharedJar {
  const { jar, self, sources, assignments, profiles } = options;
  const result: SharedJar = { names: [], unchecked: 0 };
  if (!jar) return result;
  const jarOf = new Map(profiles.map((profile) => [profile.id ?? "", profile.sharedCookieJar ?? ""]));
  const assignmentOf = new Map(assignments.map((assignment) => [assignment.sourceId ?? "", assignment]));
  for (const source of sources) {
    const id = source.id ?? "";
    if (!id || id === self) continue;
    const assignment = assignmentOf.get(id);
    if (assignment?.effective === "PROFILE_ORIGIN_PUSHED") result.unchecked += 1;
    else if (jarOf.get(assignment?.effectiveProfileId ?? "") === jar) result.names.push(source.name || id);
  }
  return result;
}
