// SPDX-License-Identifier: GPL-3.0-or-later

import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { type ChangeEvent, type FormEvent, useId, useRef, useState } from "react";
import { api, unwrap } from "../../api/client";
import { errorMessage } from "../../api/errors";
import type { ImportSourceCookiesResponse, SourceCookie } from "../../api/types";
import { ConfirmDialog, Dialog } from "../../components/Dialog";
import { Empty, ErrorBox, Loading, Mono } from "../../components/ui";
import {
  type CookieFormat,
  cookieDomains,
  cookieExpiry,
  cookieFlags,
  cookieFormats,
  countOf,
  headerNames,
  listNames,
  maxImportBytes,
  type SharedJar,
  sharedJarSources,
  skipReasonLabel,
} from "../../lib/cookies";
import { assignmentsQuery, cookiesQuery, profilesQuery, sourcesQuery } from "./queries";

/**
 * The shared jar a source uses and the other sources on it. `lookup` says whether the cookie
 * list, which names the jar, has answered. `check` is null until the other sources are known.
 */
type SharedState = { jar: string; lookup: "loading" | "failed" | "done"; check: SharedJar | null; error: unknown };

function useSharedJar(sourceId: string, jar: string, lookup: SharedState["lookup"]): SharedState {
  const sources = useQuery(sourcesQuery());
  const profiles = useQuery(profilesQuery());
  const assignments = useQuery(assignmentsQuery());
  const check =
    jar && sources.data && profiles.data && assignments.data
      ? sharedJarSources({
          jar,
          self: sourceId,
          sources: sources.data,
          assignments: assignments.data.assignments,
          profiles: profiles.data.profiles,
        })
      : null;
  return { jar, lookup, check, error: jar ? (sources.error ?? profiles.error ?? assignments.error) : null };
}

function sharedSentence({ check, error }: SharedState): string {
  if (error) return `The other sources on this jar couldn't be checked: ${errorMessage(error)}.`;
  if (!check) return "Checking which other sources use this jar…";
  const sentences: string[] = [];
  if (check.names.length) sentences.push(`Also used by ${listNames(check.names)}.`);
  else if (!check.unchecked.length) sentences.push("No other installed source uses this jar.");
  if (check.unchecked.length) {
    const [these, shares] =
      check.unchecked.length === 1
        ? ["One other source gets its", "it shares"]
        : [`${check.unchecked.length} other sources get their`, "they share"];
    sentences.push(
      `${these} network settings from a connected server, so this page can't tell whether ${shares} the jar: ${listNames(check.unchecked)}.`,
    );
  }
  return sentences.join(" ");
}

/** Names the other sources on a shared jar, or says that it isn't known whether it is shared. */
function SharedJarNote({ shared, effect }: { shared: SharedState; effect: string }) {
  if (shared.jar) {
    return (
      <div className="notice" role="note">
        <p>
          The cookie jar <Mono>{shared.jar}</Mono> is shared. {effect}
        </p>
        <p>{sharedSentence(shared)}</p>
      </div>
    );
  }
  if (shared.lookup === "done") return null;
  return (
    <p className="notice" role="note">
      {shared.lookup === "loading"
        ? "Checking whether this source's cookie jar is shared…"
        : "The cookie list couldn't be loaded, so it couldn't be checked whether this source's cookie jar is shared. If it is, this affects other sources too."}
    </p>
  );
}

/** What an import did, in one line. */
function importSummary(result: ImportSourceCookiesResponse): string {
  const skipped = (result.skippedCounts ?? []).reduce((sum, count) => sum + (count.count ?? 0), 0);
  return `Imported ${countOf(result.imported ?? 0, "cookie")}.${skipped ? ` Skipped ${skipped}.` : ""}`;
}

/** The source's cookies without their values, with the actions to import and clear them. */
export function CookiesPanel({ sourceId }: { sourceId: string }) {
  const queryClient = useQueryClient();
  const list = useQuery(cookiesQuery(sourceId));
  const cookies = list.data?.cookies ?? [];
  // A retry after a failure is loading again, though the query has been fetched after mount.
  const lookup = list.isError ? "failed" : list.isSuccess && list.isFetchedAfterMount ? "done" : "loading";
  const shared = useSharedJar(sourceId, list.data?.sharedCookieJar ?? "", lookup);
  const [dialog, setDialog] = useState<"import" | "clear" | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  // An import whose dialog was closed before it failed.
  const [importError, setImportError] = useState<unknown>(null);

  const refresh = () => queryClient.invalidateQueries({ queryKey: ["sources", sourceId] });

  const clear = useMutation({
    mutationFn: (domain: string) =>
      unwrap(
        api.DELETE("/v1/admin/sources/{sourceId}/cookies", {
          params: { path: { sourceId }, query: { domain: domain || undefined } },
        }),
      ),
    onSuccess: (response, domain) => {
      // Another dialog may be open by now, with text in it.
      setDialog((current) => (current === "clear" ? null : current));
      const where = response.sharedCookieJar ? ` from the shared jar ${response.sharedCookieJar}` : "";
      setNotice(`Removed ${countOf(response.removed ?? 0, "cookie")}${domain ? ` for ${domain}` : ""}${where}.`);
      refresh();
    },
  });

  const openDialog = (next: "import" | "clear") => {
    setNotice(null);
    setImportError(null);
    // Resetting a running clear would lose its error.
    if (!clear.isPending) clear.reset();
    setDialog(next);
  };

  return (
    <section className="card">
      <h2>Cookies</h2>
      <p className="muted small">
        Values are never shown: the service doesn't return them. Anti-bot cookies usually also need the user agent they
        were issued to, so set it on the source's network profile.
      </p>
      <div className="actions">
        <button type="button" onClick={() => openDialog("import")}>
          Import cookies
        </button>
        <button type="button" className="danger" disabled={cookies.length === 0} onClick={() => openDialog("clear")}>
          Clear cookies
        </button>
      </div>
      {shared.jar ? <SharedJarNote shared={shared} effect="Changes here reach every source that uses it." /> : null}
      {notice ? (
        <p className="success" role="status">
          {notice}
        </p>
      ) : null}
      <ErrorBox error={importError} title="Import cookies" />
      <ErrorBox error={dialog === "clear" ? null : clear.error} title="Clear cookies" />

      {list.isPending ? <Loading label="Loading cookies…" /> : null}
      {list.isError ? <ErrorBox error={list.error} title="Cookies" onRetry={() => list.refetch()} /> : null}
      {list.isSuccess && cookies.length === 0 ? <Empty>No cookies stored for this source.</Empty> : null}
      {cookies.length > 0 ? (
        <table className="table">
          <thead>
            <tr>
              <th>Name</th>
              <th>Domain</th>
              <th>Path</th>
              <th>Expires</th>
              <th>Flags</th>
            </tr>
          </thead>
          <tbody>
            {cookies.map((cookie) => (
              <tr key={`${cookie.domain}|${cookie.path}|${cookie.name}`}>
                <td>
                  <Mono>{cookie.name}</Mono>
                </td>
                <td>{cookie.domain || "—"}</td>
                <td>{cookie.path || "/"}</td>
                <td>{cookieExpiry(cookie)}</td>
                <td className="small">{cookieFlags(cookie).join(", ") || "—"}</td>
              </tr>
            ))}
          </tbody>
        </table>
      ) : null}

      {dialog === "import" ? (
        <ImportDialog
          sourceId={sourceId}
          shared={shared}
          onImported={refresh}
          onClose={() => setDialog(null)}
          onLateResult={(result) => {
            const jar = result.sharedCookieJar ? ` They went into the shared jar ${result.sharedCookieJar}.` : "";
            setNotice(`${importSummary(result)}${jar}`);
          }}
          onLateError={setImportError}
        />
      ) : null}
      {dialog === "clear" ? (
        <ClearDialog
          cookies={cookies}
          shared={shared}
          pending={clear.isPending}
          error={clear.error}
          onConfirm={(domain) => clear.mutate(domain)}
          onClose={() => {
            // A running clear reports on the page when it ends.
            if (!clear.isPending) clear.reset();
            setDialog(null);
          }}
        />
      ) : null}
    </section>
  );
}

/**
 * Paste cookies in one of the formats. The text is a login secret: it is sent once as a request body
 * (never in the URL, browser storage or a query cache), emptied after a successful import and when the dialog
 * closes. A chosen file is read here in the browser into the same field.
 * This is a plain request rather than a mutation, because a mutation keeps its variables in the cache.
 * If the dialog is closed while the request runs, the outcome goes to `onLateResult` or `onLateError`.
 */
function ImportDialog({
  sourceId,
  shared,
  onImported,
  onClose,
  onLateResult,
  onLateError,
}: {
  sourceId: string;
  shared: SharedState;
  onImported: () => void;
  onClose: () => void;
  onLateResult: (result: ImportSourceCookiesResponse) => void;
  onLateError: (error: unknown) => void;
}) {
  const formatId = useId();
  const textId = useId();
  const urlId = useId();
  const hintId = useId();
  const fileId = useId();
  // Only the latest chosen file is taken.
  const latestRead = useRef(0);
  const [reading, setReading] = useState(false);
  const closed = useRef(false);
  const [fileError, setFileError] = useState<string | null>(null);
  const [format, setFormat] = useState<CookieFormat>("COOKIE_FORMAT_NETSCAPE");
  const [text, setText] = useState("");
  const [url, setUrl] = useState("");
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const [result, setResult] = useState<ImportSourceCookiesResponse | null>(null);
  const isHeader = format === "COOKIE_FORMAT_HEADER";
  const preview = isHeader && text.trim() ? headerNames(text) : null;

  const readFile = async (event: ChangeEvent<HTMLInputElement>) => {
    const input = event.target;
    const file = input.files?.[0];
    if (!file) return;
    // A browser reports no change when the file an input holds is picked again.
    input.value = "";
    const read = ++latestRead.current;
    setFileError(null);
    setError(null);
    setResult(null);
    const fail = (message: string) => {
      setText("");
      setFileError(message);
      setReading(false);
    };
    if (file.size > maxImportBytes) {
      fail("That file is larger than 1 MiB, so it wasn't read. Export the cookies of this source's site only.");
      return;
    }
    setReading(true);
    try {
      const content = await file.text();
      if (read !== latestRead.current) return;
      if (!content.trim()) {
        fail("That file is empty.");
        return;
      }
      setText(content);
      setReading(false);
    } catch {
      if (read === latestRead.current) fail("That file couldn't be read.");
    }
  };

  const close = () => {
    closed.current = true;
    setText("");
    setUrl("");
    onClose();
  };

  const submit = async (event: FormEvent) => {
    event.preventDefault();
    if (pending || reading || !text.trim() || shared.lookup === "loading") return;
    setPending(true);
    setError(null);
    setResult(null);
    try {
      const response = await unwrap(
        api.POST("/v1/admin/sources/{sourceId}/cookies/import", {
          params: { path: { sourceId } },
          body: { format, text, url: isHeader && url.trim() ? url.trim() : undefined },
        }),
      );
      setResult(response);
      setText("");
      onImported();
      if (closed.current) onLateResult(response);
    } catch (cause) {
      setError(cause);
      if (closed.current) onLateError(cause);
    } finally {
      setPending(false);
    }
  };

  return (
    <Dialog title="Import cookies" wide onClose={close}>
      <form className="cookie-import" onSubmit={submit} autoComplete="off">
        <div className="field">
          <label className="field-label" htmlFor={formatId}>
            Format
          </label>
          <select
            id={formatId}
            value={format}
            disabled={pending}
            onChange={(event) => setFormat(event.target.value as CookieFormat)}
          >
            {cookieFormats.map((option) => (
              <option key={option.value} value={option.value}>
                {option.label}
              </option>
            ))}
          </select>
        </div>
        {isHeader ? (
          <div className="field">
            <label className="field-label" htmlFor={urlId}>
              Page the header was sent to
            </label>
            <input
              id={urlId}
              type="text"
              value={url}
              placeholder="Empty: the source's home page"
              autoComplete="off"
              spellCheck={false}
              disabled={pending}
              onChange={(event) => setUrl(event.target.value)}
            />
          </div>
        ) : null}
        <div className="field">
          <label className="field-label" htmlFor={textId}>
            Cookies
          </label>
          <textarea
            id={textId}
            name="cookie-text"
            className="mono"
            rows={8}
            value={text}
            autoComplete="off"
            autoCapitalize="none"
            autoCorrect="off"
            spellCheck={false}
            data-lpignore="true"
            data-form-type="other"
            aria-describedby={hintId}
            disabled={pending}
            onChange={(event) => setText(event.target.value)}
          />
          <span className="field-hint" id={hintId}>
            The service stores these cookies and never shows their values again. This field is emptied after a
            successful import.
          </span>
        </div>
        <div className="field">
          <label className="field-label" htmlFor={fileId}>
            Or read them from a file (up to 1 MiB)
          </label>
          <input id={fileId} type="file" disabled={pending} onChange={readFile} />
          {fileError ? (
            <span className="error-box" role="alert">
              {fileError}
            </span>
          ) : null}
        </div>
        {preview ? (
          <div className="header-preview" aria-live="polite">
            <p>Names to import: {preview.names.length ? <Mono>{preview.names.join(", ")}</Mono> : "none"}</p>
            {preview.unreadable ? (
              <p className="notice">
                {countOf(preview.unreadable, "entry", "entries")} can't be read as a cookie, so{" "}
                {preview.unreadable === 1 ? "it won't" : "they won't"} be imported. Check the text: each entry needs the
                form name=value, with a semicolon between entries.
              </p>
            ) : null}
          </div>
        ) : null}
        <SharedJarNote shared={shared} effect="Imported cookies reach every source that uses it." />
        <ErrorBox error={error} />
        {result ? <ImportResult result={result} /> : null}
        <div className="actions">
          <button
            type="submit"
            className="primary"
            disabled={pending || reading || !text.trim() || shared.lookup === "loading"}
          >
            {pending ? "Importing…" : "Import"}
          </button>
          <button type="button" onClick={close}>
            {result && !text ? "Close" : "Cancel"}
          </button>
        </div>
      </form>
    </Dialog>
  );
}

/** How many cookies were imported and why others were skipped. Only counts and names, never values. */
function ImportResult({ result }: { result: ImportSourceCookiesResponse }) {
  const counts = (result.skippedCounts ?? []).filter((count) => (count.count ?? 0) > 0);
  return (
    <div className="import-result" role="status">
      <p>{importSummary(result)}</p>
      {result.sharedCookieJar ? (
        <p className="small">
          The shared jar <Mono>{result.sharedCookieJar}</Mono> took them, so every source that uses it gets them.
        </p>
      ) : null}
      {counts.length ? (
        <ul className="small">
          {counts.map((count) => (
            <li key={count.reason}>
              {countOf(count.count ?? 0, "entry", "entries")}: {skipReasonLabel(count.reason)}
            </li>
          ))}
        </ul>
      ) : null}
      {result.skipped?.length ? (
        <ul className="small">
          {result.skipped.map((entry) => (
            <li key={`${entry.position}-${entry.reason}`}>
              Entry {entry.position}
              {entry.name ? (
                <>
                  {" "}
                  <Mono>{entry.name}</Mono>
                </>
              ) : (
                " (unreadable)"
              )}
              : {skipReasonLabel(entry.reason)}
            </li>
          ))}
        </ul>
      ) : null}
    </div>
  );
}

/** Clears everything or one domain (and its subdomains). It can't be undone, so it asks first. */
function ClearDialog({
  cookies,
  shared,
  pending,
  error,
  onConfirm,
  onClose,
}: {
  cookies: SourceCookie[];
  shared: SharedState;
  pending: boolean;
  error: unknown;
  onConfirm: (domain: string) => void;
  onClose: () => void;
}) {
  const selectId = useId();
  const [domain, setDomain] = useState("");
  return (
    <ConfirmDialog
      title="Clear this source's cookies"
      confirmLabel={domain ? `Clear cookies for ${domain}` : "Clear all cookies"}
      pending={pending}
      disabled={shared.lookup === "loading"}
      error={error}
      onConfirm={() => onConfirm(domain)}
      onClose={onClose}
    >
      <div className="field">
        <label className="field-label" htmlFor={selectId}>
          Remove
        </label>
        <select id={selectId} value={domain} disabled={pending} onChange={(event) => setDomain(event.target.value)}>
          <option value="">All cookies ({cookies.length})</option>
          {cookieDomains(cookies).map((name) => (
            <option key={name} value={name}>
              {name} and its subdomains
            </option>
          ))}
        </select>
      </div>
      <p className="notice">
        This can't be undone. Requests and WebViews already running can't bring the cookies back.
      </p>
      <SharedJarNote shared={shared} effect="Clearing here removes them for every source that uses it." />
    </ConfirmDialog>
  );
}
