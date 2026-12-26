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
  /** The cookie names the text would import, in order, each once. */
  names: string[];
  /** Entries the service can't read as a cookie, for example a bare value. They are not imported. */
  unreadable: number;
};

/** The most characters a cookie's name and value may have together. */
const maxCookieChars = 4096;

// What the service trims. String.prototype.trim differs: it also takes a byte order mark.
const space = "[\\t-\\r\\x1c-\\x1f\\p{Zs}\\p{Zl}\\p{Zp}]";
const outerSpace = new RegExp(`^${space}+|${space}+$`, "gu");
const trim = (text: string) => text.replace(outerSpace, "");

/** Printable ASCII, the only characters a request can carry. */
const printable = /^[ -~]*$/;
const nameSeparators = /[ ;,="]/;

/**
 * Splits a `Cookie` header the way the service does. An entry it would refuse is null, so
 * the list keeps every entry's position. The rules mirror `CookieImport` in the service.
 */
export function headerPairs(text: string): ({ name: string; value: string } | null)[] {
  return trim(text)
    .replace(/^cookie:/i, "")
    .split(";")
    .filter((pair) => trim(pair))
    .map((pair) => {
      const equals = pair.indexOf("=");
      if (equals < 0) return null;
      const name = trim(pair.slice(0, equals));
      const value = trim(pair.slice(equals + 1));
      const valid =
        name !== "" &&
        printable.test(name) &&
        !nameSeparators.test(name) &&
        printable.test(value) &&
        name.length + value.length <= maxCookieChars;
      return valid ? { name, value } : null;
    });
}

/**
 * The names a `name=value; name=value` header would import, read before anything is sent.
 * Values are never shown. An entry that can't be read is only counted, so a bare secret
 * pasted by mistake doesn't show up as a name.
 */
export function headerNames(text: string): HeaderPreview {
  const pairs = headerPairs(text);
  return {
    names: [...new Set(pairs.flatMap((pair) => (pair ? [pair.name] : [])))],
    unreadable: pairs.filter((pair) => !pair).length,
  };
}

/** The most text one import takes, in bytes. The service refuses more. */
export const maxImportBytes = 1024 * 1024;

const maxListed = 10;

/** "a, b, c", with everything past the tenth name as "and N more". */
export function listNames(names: string[]): string {
  const listed = names.slice(0, maxListed).join(", ");
  return names.length > maxListed ? `${listed} and ${names.length - maxListed} more` : listed;
}

export type SharedJar = {
  /** The other installed sources whose profile uses this jar. */
  names: string[];
  /** Sources on a profile a host pushed. The service doesn't list that profile's jar, so they can't be checked. */
  unchecked: string[];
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
  const result: SharedJar = { names: [], unchecked: [] };
  if (!jar) return result;
  const jarOf = new Map(profiles.map((profile) => [profile.id ?? "", profile.sharedCookieJar ?? ""]));
  const assignmentOf = new Map(assignments.map((assignment) => [assignment.sourceId ?? "", assignment]));
  for (const source of sources) {
    const id = source.id ?? "";
    if (!id || id === self) continue;
    const assignment = assignmentOf.get(id);
    // Languages of one source share its name, so the language tells them apart.
    const name = source.lang ? `${source.name || id} (${source.lang})` : source.name || id;
    if (assignment?.effective === "PROFILE_ORIGIN_PUSHED") result.unchecked.push(name);
    else if (jarOf.get(assignment?.effectiveProfileId ?? "") === jar) result.names.push(name);
  }
  return result;
}
