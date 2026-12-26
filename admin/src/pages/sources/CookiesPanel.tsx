// SPDX-License-Identifier: GPL-3.0-or-later

import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { type FormEvent, useId, useState } from "react";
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
  type SharedJar,
  sharedJarSources,
  skipReasonLabel,
} from "../../lib/cookies";
import { assignmentsQuery, cookiesQuery, profilesQuery, sourcesQuery } from "./queries";

/** The shared jar a source uses and the other sources on it. `check` is null until they are known. */
type SharedState = { jar: string; check: SharedJar | null; error: unknown };

function useSharedJar(sourceId: string, jar: string): SharedState {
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
  return { jar, check, error: jar ? (sources.error ?? profiles.error ?? assignments.error) : null };
}

function sharedSentence({ check, error }: SharedState): string {
  if (error) return `The other sources on this jar couldn't be checked: ${errorMessage(error)}.`;
  if (!check) return "Checking which other sources use this jar…";
  const others = check.names.length
    ? `Also used by ${check.names.join(", ")}.`
    : "No other installed source uses this jar.";
  if (!check.unchecked) return others;
  const sources = check.unchecked === 1 ? "source uses" : "sources use";
  return `${others} ${check.unchecked} ${sources} a profile a host pushed: whether they share this jar can't be checked.`;
}

/** Names the other sources on a shared jar. `effect` says what the action does to them. */
function SharedJarNote({ shared, effect }: { shared: SharedState; effect: string }) {
  if (!shared.jar) return null;
  return (
    <div className="notice" role="note">
      <p>
        The cookie jar <Mono>{shared.jar}</Mono> is shared. {effect}
      </p>
      <p>{sharedSentence(shared)}</p>
    </div>
  );
}

/** The source's cookies without their values, with the actions to import and clear them. */
export function CookiesPanel({ sourceId }: { sourceId: string }) {
  const queryClient = useQueryClient();
  const list = useQuery(cookiesQuery(sourceId));
  const cookies = list.data?.cookies ?? [];
  const shared = useSharedJar(sourceId, list.data?.sharedCookieJar ?? "");
  const [dialog, setDialog] = useState<"import" | "clear" | null>(null);
  const [notice, setNotice] = useState<string | null>(null);

  const refresh = () => queryClient.invalidateQueries({ queryKey: ["sources", sourceId] });

  const clear = useMutation({
    mutationFn: (domain: string) =>
      unwrap(
        api.DELETE("/v1/admin/sources/{sourceId}/cookies", {
          params: { path: { sourceId }, query: { domain: domain || undefined } },
        }),
      ),
    onSuccess: (response, domain) => {
      setDialog(null);
      setNotice(`Removed ${countOf(response.removed ?? 0, "cookie")}${domain ? ` for ${domain}` : ""}.`);
      refresh();
    },
  });

  const openDialog = (next: "import" | "clear") => {
    setNotice(null);
    clear.reset();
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
      {shared.jar ? <SharedJarNote shared={shared} effect="Changes here reach them too." /> : null}
      {notice ? (
        <p className="success" role="status">
          {notice}
        </p>
      ) : null}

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
        <ImportDialog sourceId={sourceId} shared={shared} onImported={refresh} onClose={() => setDialog(null)} />
      ) : null}
      {dialog === "clear" ? (
        <ClearDialog
          cookies={cookies}
          shared={shared}
          pending={clear.isPending}
          error={clear.error}
          onConfirm={(domain) => clear.mutate(domain)}
          onClose={() => {
            clear.reset();
            setDialog(null);
          }}
        />
      ) : null}
    </section>
  );
}

/**
 * Paste cookies in one of the formats. The text is a login secret: it is sent once as a request body
 * (never in the URL, storage or a query cache), emptied after a successful import and when the dialog closes.
 * This is a plain request rather than a mutation, because a mutation keeps its variables in the cache.
 */
function ImportDialog({
  sourceId,
  shared,
  onImported,
  onClose,
}: {
  sourceId: string;
  shared: SharedState;
  onImported: () => void;
  onClose: () => void;
}) {
  const formatId = useId();
  const textId = useId();
  const urlId = useId();
  const hintId = useId();
  const [format, setFormat] = useState<CookieFormat>("COOKIE_FORMAT_NETSCAPE");
  const [text, setText] = useState("");
  const [url, setUrl] = useState("");
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const [result, setResult] = useState<ImportSourceCookiesResponse | null>(null);
  const isHeader = format === "COOKIE_FORMAT_HEADER";
  const preview = isHeader && text.trim() ? headerNames(text) : null;

  const close = () => {
    setText("");
    setUrl("");
    onClose();
  };

  const submit = async (event: FormEvent) => {
    event.preventDefault();
    if (pending || !text.trim()) return;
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
    } catch (cause) {
      setError(cause);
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
            Sent once, then emptied after a successful import. It is never stored or shown again.
          </span>
        </div>
        {preview ? (
          <div className="header-preview" aria-live="polite">
            <p>Names to import: {preview.names.length ? <Mono>{preview.names.join(", ")}</Mono> : "none"}</p>
            {preview.unnamed ? (
              <p className="notice">
                {countOf(preview.unnamed, "entry", "entries")} {preview.unnamed === 1 ? "has" : "have"} no cookie name,
                so {preview.unnamed === 1 ? "it won't" : "they won't"} be imported. A bare value is not a name: check
                the text.
              </p>
            ) : null}
          </div>
        ) : null}
        {shared.jar ? <SharedJarNote shared={shared} effect="Imported cookies reach them too." /> : null}
        <ErrorBox error={error} />
        {result ? <ImportResult result={result} /> : null}
        <div className="actions">
          <button type="submit" className="primary" disabled={pending || !text.trim()}>
            {pending ? "Importing…" : "Import"}
          </button>
          <button type="button" onClick={close}>
            Cancel
          </button>
        </div>
      </form>
    </Dialog>
  );
}

/** How many cookies were imported and why others were skipped. Only counts and names, never values. */
function ImportResult({ result }: { result: ImportSourceCookiesResponse }) {
  const counts = (result.skippedCounts ?? []).filter((count) => (count.count ?? 0) > 0);
  const skipped = counts.reduce((sum, count) => sum + (count.count ?? 0), 0);
  return (
    <div className="import-result" role="status">
      <p>
        Imported {countOf(result.imported ?? 0, "cookie")}.{skipped ? ` Skipped ${skipped}.` : ""}
      </p>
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
      <SharedJarNote shared={shared} effect="Clearing here removes them for those sources too." />
    </ConfirmDialog>
  );
}
