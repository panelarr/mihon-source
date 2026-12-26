// SPDX-License-Identifier: GPL-3.0-or-later

import { act, fireEvent, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse, http } from "msw";
import { describe, expect, it } from "vitest";
import { createDb, createHandlers, grpcError } from "../../mocks/handlers";
import { renderApp } from "../../test/render";
import { server } from "../../test/setup";

// Made-up values only.
const NETSCAPE = [
  "# Netscape HTTP Cookie File",
  "example.com\tFALSE\t/\tFALSE\t0\tsession-example\tmade-up-value-1",
  ".example.com\tTRUE\t/\tTRUE\t1893456000\tclearance-example\tmade-up-value-2",
  "example.com\tFALSE\t/\tFALSE\t1000\told-example\tmade-up-value-3",
  "broken line",
].join("\n");

/** Opens the Import dialog on source 1001's Cookies tab and returns it with its textarea. */
async function openImport() {
  await userEvent.click(await screen.findByRole("button", { name: "Import cookies" }));
  const dialog = await screen.findByRole("dialog");
  // Import waits for the cookie list, which names a shared jar.
  await waitFor(() => expect(within(dialog).queryByText(/Checking whether/)).not.toBeInTheDocument());
  return { dialog, field: within(dialog).getByRole("textbox", { name: "Cookies" }) };
}

/** Holds back matching requests until `release`; the mock API then answers them as usual. */
function hold(method: "get" | "post" | "delete", path: string) {
  let release = () => {};
  const gate = new Promise<void>((resolve) => {
    release = resolve;
  });
  const requests: Request[] = [];
  server.use(
    http[method](path, async ({ request }) => {
      requests.push(request.clone());
      await gate;
    }),
  );
  return { requests, release: () => release() };
}

const LIST = "*/v1/admin/sources/:sourceId/cookies";
const IMPORT = "*/v1/admin/sources/:sourceId/cookies/import";

async function paste(field: HTMLElement, text: string) {
  await userEvent.click(field);
  await userEvent.paste(text);
}

const click = (scope: HTMLElement, name: string) => userEvent.click(within(scope).getByRole("button", { name }));

const noDialog = () => waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());

describe("source cookies", () => {
  it("lists cookies with their domain, path, expiry and flags, and never their values", async () => {
    const app = renderApp("/sources/1001?tab=cookies");
    const row = (await screen.findByText("cart-example")).closest("tr") as HTMLElement;
    expect(within(row).getByText("shop.example.com")).toBeInTheDocument();
    expect(within(row).getByText("Session")).toBeInTheDocument();
    expect(within(row).getByText("Host only")).toBeInTheDocument();
    expect(screen.getByText(/Values are never shown/)).toBeInTheDocument();
    expect(screen.queryByText(/made-up-cart/)).not.toBeInTheDocument();
    expect(screen.queryByText(/is shared/)).not.toBeInTheDocument();
    app.dispose();
  });

  it("shows a secure cookie's expiry and flags, and the shared jar's other sources", async () => {
    const app = renderApp("/sources/2001?tab=cookies");
    const row = (await screen.findByText("clearance-example")).closest("tr") as HTMLElement;
    expect(within(row).getByText(/2030/)).toBeInTheDocument();
    expect(within(row).getByText("Secure, HttpOnly, SameSite Lax")).toBeInTheDocument();
    expect(screen.getByText("shared-example")).toBeInTheDocument();
    // The only other source is on a pushed profile, so nothing says that no source uses the jar.
    expect(screen.getByText(/can't tell whether it shares the jar/)).toBeInTheDocument();
    expect(screen.queryByText(/No other installed source/)).not.toBeInTheDocument();
    app.dispose();
  });

  it("says so when there are no cookies", async () => {
    server.use(http.get("*/v1/admin/sources/:sourceId/cookies", () => HttpResponse.json({})));
    const app = renderApp("/sources/1001?tab=cookies");
    expect(await screen.findByText("No cookies stored for this source.")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Clear cookies" })).toBeDisabled();
    app.dispose();
  });

  it("shows the API's error when the cookies can't be listed", async () => {
    server.use(http.get("*/v1/admin/sources/:sourceId/cookies", () => grpcError("NOT_FOUND", "no source 1001")));
    const app = renderApp("/sources/1001?tab=cookies");
    expect(await screen.findByRole("alert")).toHaveTextContent("no source 1001");
    app.dispose();
  });

  it("imports pasted cookies, empties the field and reports what was skipped", async () => {
    const posts: { url: string; body: unknown }[] = [];
    server.events.on("request:start", async ({ request }) => {
      if (request.method === "POST") posts.push({ url: request.url, body: await request.clone().json() });
    });
    const app = renderApp("/sources/1001?tab=cookies");
    const { dialog, field } = await openImport();
    expect(field).toHaveAttribute("autocomplete", "off");
    expect(field).toHaveAttribute("spellcheck", "false");

    await userEvent.click(field);
    await userEvent.paste(NETSCAPE);
    await userEvent.click(within(dialog).getByRole("button", { name: "Import" }));

    expect(await within(dialog).findByText(/Imported 2 cookies\. Skipped 2\./)).toBeInTheDocument();
    expect(within(dialog).getByText("1 entry: already expired")).toBeInTheDocument();
    expect(within(dialog).getByText("1 entry: not readable as a cookie")).toBeInTheDocument();
    expect(within(dialog).getByText(/^Entry 4/)).toHaveTextContent("Entry 4 old-example: already expired");
    expect(within(dialog).getByText(/^Entry 5/)).toHaveTextContent("Entry 5 (unreadable): not readable as a cookie");
    expect(field).toHaveValue("");

    expect(posts).toEqual([
      { url: expect.not.stringContaining("made-up"), body: { format: "COOKIE_FORMAT_NETSCAPE", text: NETSCAPE } },
    ]);
    expect(await screen.findByText("session-example")).toBeInTheDocument();
    server.events.removeAllListeners();
    app.dispose();
  });

  it("keeps the pasted text when the import fails, and shows the error", async () => {
    server.use(
      http.post("*/v1/admin/sources/:sourceId/cookies/import", () =>
        grpcError("INVALID_ARGUMENT", "the text has no cookies"),
      ),
    );
    const app = renderApp("/sources/1001?tab=cookies");
    const { dialog, field } = await openImport();
    await userEvent.click(field);
    await userEvent.paste(NETSCAPE);
    await userEvent.click(within(dialog).getByRole("button", { name: "Import" }));

    expect(await within(dialog).findByRole("alert")).toHaveTextContent("the text has no cookies");
    expect(field).toHaveValue(NETSCAPE);
    app.dispose();
  });

  it("lists the names a header will import, before sending, without any value", async () => {
    const app = renderApp("/sources/1001?tab=cookies");
    const { dialog, field } = await openImport();
    await userEvent.selectOptions(within(dialog).getByLabelText("Format"), "COOKIE_FORMAT_HEADER");
    await userEvent.click(field);
    await userEvent.paste("session-example=made-up-value-9; theme=made-up-value-8; made-up-value-7");

    expect(await within(dialog).findByText("session-example, theme")).toBeInTheDocument();
    expect(within(dialog).getByText(/1 entry can't be read as a cookie/)).toBeInTheDocument();
    const preview = dialog.querySelector(".header-preview") as HTMLElement;
    expect(preview.textContent).not.toContain("made-up-value");
    app.dispose();
  });

  it("empties the field when the dialog closes", async () => {
    const app = renderApp("/sources/1001?tab=cookies");
    const { dialog, field } = await openImport();
    await userEvent.click(field);
    await userEvent.paste(NETSCAPE);
    await userEvent.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());

    const reopened = await openImport();
    expect(reopened.field).toHaveValue("");
    app.dispose();
  });

  it("clears all cookies after a confirmation that says it can't be undone", async () => {
    const deletes: string[] = [];
    server.events.on("request:start", ({ request }) => {
      if (request.method === "DELETE") deletes.push(request.url);
    });
    const app = renderApp("/sources/1001?tab=cookies");
    await userEvent.click(await screen.findByRole("button", { name: "Clear cookies" }));
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText(/can't be undone/)).toBeInTheDocument();
    await userEvent.click(within(dialog).getByRole("button", { name: "Clear all cookies" }));

    expect(await screen.findByText("No cookies stored for this source.")).toBeInTheDocument();
    expect(screen.getByRole("status")).toHaveTextContent("Removed 2 cookies.");
    expect(deletes).toHaveLength(1);
    expect(new URL(deletes[0] ?? "").searchParams.has("domain")).toBe(false);
    server.events.removeAllListeners();
    app.dispose();
  });

  it("clears one domain and its subdomains, and only that", async () => {
    const deletes: string[] = [];
    server.events.on("request:start", ({ request }) => {
      if (request.method === "DELETE") deletes.push(request.url);
    });
    const app = renderApp("/sources/1001?tab=cookies");
    await userEvent.click(await screen.findByRole("button", { name: "Clear cookies" }));
    const dialog = await screen.findByRole("dialog");
    await userEvent.selectOptions(within(dialog).getByLabelText("Remove"), "shop.example.com");
    await userEvent.click(within(dialog).getByRole("button", { name: "Clear cookies for shop.example.com" }));

    expect(await screen.findByText("Removed 1 cookie for shop.example.com.")).toBeInTheDocument();
    expect(new URL(deletes[0] ?? "").searchParams.get("domain")).toBe("shop.example.com");
    expect(screen.queryByText("cart-example")).not.toBeInTheDocument();
    expect(screen.getByText("theme-example")).toBeInTheDocument();
    server.events.removeAllListeners();
    app.dispose();
  });

  it("names the other sources on a shared jar in both confirmations", async () => {
    const db = createDb();
    db.assignments.set("1001", "via-proxy");
    server.resetHandlers(...createHandlers(db));
    const app = renderApp("/sources/1001?tab=cookies");
    expect(await screen.findByText(/Also used by Sample Comics \(en\)/)).toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: "Clear cookies" }));
    let dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText("shared-example")).toBeInTheDocument();
    expect(within(dialog).getByText(/Also used by Sample Comics/)).toBeInTheDocument();
    await userEvent.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());

    await userEvent.click(screen.getByRole("button", { name: "Import cookies" }));
    dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText("shared-example")).toBeInTheDocument();
    expect(within(dialog).getByText(/Also used by Sample Comics/)).toBeInTheDocument();
    app.dispose();
  });

  it("says when the other sources on a shared jar can't be checked", async () => {
    const db = createDb();
    db.assignments.set("1001", "via-proxy");
    server.resetHandlers(...createHandlers(db));
    server.use(
      http.get("*/v1/admin/assignments", () => grpcError("PERMISSION_DENIED", "this call needs the 'admin' scope")),
    );
    const app = renderApp("/sources/1001?tab=cookies");
    expect(await screen.findByText(/couldn't be checked/)).toBeInTheDocument();
    app.dispose();
  });

  it("says which sources on a connected server's settings can't be checked, without contradicting itself", async () => {
    const db = createDb();
    db.assignments.set("2001", "");
    db.assignments.set("1001", "via-proxy");
    server.resetHandlers(...createHandlers(db));
    const app = renderApp("/sources/1001?tab=cookies");
    const note = await screen.findByText(/connected server/);
    expect(note).toHaveTextContent(
      "One other source gets its network settings from a connected server, so this page can't tell whether it shares the jar: Example Source (fr).",
    );
    expect(note).not.toHaveTextContent("No other installed source");
    app.dispose();
  });

  it.each([
    [
      1,
      "One other source gets its network settings from a connected server, so this page can't tell whether it shares the jar: ",
    ],
    [
      2,
      "2 other sources get their network settings from a connected server, so this page can't tell whether they share the jar: ",
    ],
  ])("words %i uncheckable source(s) as other sources", async (count, sentence) => {
    const db = createDb();
    if (count === 2) db.pushed.set("2001", "made-up-profile");
    db.assignments.set("1001", "via-proxy");
    server.resetHandlers(...createHandlers(db));
    const app = renderApp("/sources/1001?tab=cookies");
    expect(await screen.findByText(/connected server/)).toHaveTextContent(sentence);
    app.dispose();
  });

  it("waits again while a failed list is retried, before letting an import through", async () => {
    server.use(http.get(LIST, () => grpcError("UNAVAILABLE", "the list failed")));
    const app = renderApp("/sources/1001?tab=cookies");
    const retry = await screen.findByRole("button", { name: "Retry" });
    const list = hold("get", LIST);
    await userEvent.click(retry);
    await userEvent.click(screen.getByRole("button", { name: "Import cookies" }));
    const dialog = await screen.findByRole("dialog");
    await paste(within(dialog).getByRole("textbox", { name: "Cookies" }), NETSCAPE);
    expect(within(dialog).getByText(/Checking whether this source's cookie jar is shared/)).toBeInTheDocument();
    expect(within(dialog).getByRole("button", { name: "Import" })).toBeDisabled();

    list.release();
    await waitFor(() => expect(within(dialog).getByRole("button", { name: "Import" })).toBeEnabled());
    app.dispose();
  });

  it("fetches the list again on return to the tab, and Clear waits for it", async () => {
    const app = renderApp("/sources/1001?tab=cookies");
    await screen.findByText("cart-example");
    await userEvent.click(screen.getByRole("tab", { name: "Popular" }));
    const list = hold("get", LIST);
    await userEvent.click(screen.getByRole("tab", { name: "Cookies" }));
    await waitFor(() => expect(list.requests).toHaveLength(1));
    await userEvent.click(screen.getByRole("button", { name: "Clear cookies" }));
    const dialog = await screen.findByRole("dialog");
    const confirm = within(dialog).getByRole("button", { name: "Clear all cookies" });
    expect(confirm).toBeDisabled();

    list.release();
    await waitFor(() => expect(confirm).toBeEnabled());
    app.dispose();
  });

  it("stays open when the file input's own cancel event bubbles up, and still closes on Escape", async () => {
    const app = renderApp("/sources/1001?tab=cookies");
    const { dialog, field } = await openImport();
    await paste(field, NETSCAPE);
    fireEvent(within(dialog).getByLabelText(/from a file/), new Event("cancel", { bubbles: true }));
    expect(screen.getByRole("dialog")).toBeInTheDocument();
    expect(field).toHaveValue(NETSCAPE);

    // What Escape does: the dialog itself gets the cancel event.
    fireEvent(dialog, new Event("cancel", { cancelable: true }));
    await noDialog();
    app.dispose();
  });

  /** A file whose text arrives only when `finish` is called. */
  function slowFile(content: string) {
    let finish = () => {};
    const file = new File([content], "cookies.txt", { type: "text/plain" });
    const read = new Promise<string>((resolve) => {
      finish = () => resolve(content);
    });
    file.text = () => read;
    return { file, finish: () => act(async () => finish()) };
  }

  it("keeps the latest chosen file, and doesn't import while one is read", async () => {
    const sent = hold("post", IMPORT);
    const app = renderApp("/sources/1001?tab=cookies");
    const { dialog, field } = await openImport();
    const input = within(dialog).getByLabelText<HTMLInputElement>(/from a file/);
    await paste(field, "made-up earlier text");
    const first = slowFile("made-up first file");
    const second = slowFile("made-up second file");

    await userEvent.upload(input, first.file);
    const submit = within(dialog).getByRole("button", { name: "Import" });
    expect(submit).toBeDisabled();
    fireEvent.submit(dialog.querySelector("form") as HTMLFormElement);
    await userEvent.upload(input, second.file);
    await second.finish();
    await first.finish();

    expect(field).toHaveValue("made-up second file");
    expect(submit).toBeEnabled();
    expect(sent.requests).toHaveLength(0);
    app.dispose();
  });

  it("resets the file input after each choice, so the same file can be picked again", async () => {
    const app = renderApp("/sources/1001?tab=cookies");
    const { dialog, field } = await openImport();
    const input = within(dialog).getByLabelText<HTMLInputElement>(/from a file/);
    await userEvent.upload(input, new File([NETSCAPE], "cookies.txt", { type: "text/plain" }));
    await waitFor(() => expect(field).toHaveValue(NETSCAPE));
    expect(input.value).toBe("");
    app.dispose();
  });

  it.each([
    ["is empty", "", "That file is empty."],
    ["can't be read", null, "That file couldn't be read."],
    ["is too large", "x".repeat(1024 * 1024 + 1), "larger than 1 MiB"],
  ])("empties the field and says why when the next file %s", async (_, content, message) => {
    const app = renderApp("/sources/1001?tab=cookies");
    const { dialog, field } = await openImport();
    const input = within(dialog).getByLabelText<HTMLInputElement>(/from a file/);
    await userEvent.upload(input, new File([NETSCAPE], "cookies.txt", { type: "text/plain" }));
    await waitFor(() => expect(field).toHaveValue(NETSCAPE));
    const file = new File([content ?? "x"], "cookies.txt", { type: "text/plain" });
    if (content === null) file.text = () => Promise.reject(new Error("made-up read failure"));
    await userEvent.upload(input, file);

    expect(await within(dialog).findByRole("alert")).toHaveTextContent(message);
    expect(field).toHaveValue("");
    app.dispose();
  });

  it("drops the pasted login when the source changes", async () => {
    const app = renderApp("/sources/2001?tab=cookies");
    await screen.findByText("clearance-example");
    await act(() =>
      app.router.navigate({ to: "/sources/$sourceId", params: { sourceId: "1001" }, search: { tab: "cookies" } }),
    );
    await screen.findByText("cart-example");
    const { field } = await openImport();
    await paste(field, NETSCAPE);

    act(() => app.router.history.back());
    await screen.findByText("clearance-example");
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    const reopened = await openImport();
    expect(reopened.field).toHaveValue("");
    app.dispose();
  });

  it("imports a header as copied from a browser, and sends its URL", async () => {
    const sent = hold("post", IMPORT);
    sent.release();
    const app = renderApp("/sources/1001?tab=cookies");
    const { dialog, field } = await openImport();
    await userEvent.selectOptions(within(dialog).getByLabelText("Format"), "COOKIE_FORMAT_HEADER");
    await userEvent.type(within(dialog).getByLabelText("Page the header was sent to"), " https://example.com/page ");
    await paste(field, "Cookie: a=made-up-1; b=made-up-2");
    expect(within(dialog).getByText("a, b")).toBeInTheDocument();
    expect(within(dialog).queryByText(/can't be read/)).not.toBeInTheDocument();
    await click(dialog, "Import");

    expect(await within(dialog).findByText("Imported 2 cookies.")).toBeInTheDocument();
    expect(await sent.requests[0]?.json()).toEqual({
      format: "COOKIE_FORMAT_HEADER",
      text: "Cookie: a=made-up-1; b=made-up-2",
      url: "https://example.com/page",
    });
    // The × button is also named "Close".
    expect(within(dialog).getByText("Close", { selector: "button" })).toBeInTheDocument();
    expect(within(dialog).queryByRole("button", { name: "Cancel" })).not.toBeInTheDocument();
    app.dispose();
  });

  it("sends the chosen format", async () => {
    const sent = hold("post", IMPORT);
    sent.release();
    const app = renderApp("/sources/1001?tab=cookies");
    const { dialog, field } = await openImport();
    await userEvent.selectOptions(within(dialog).getByLabelText("Format"), "COOKIE_FORMAT_JSON");
    await paste(field, "[]");
    await click(dialog, "Import");
    await within(dialog).findByText("Imported 0 cookies.");
    expect(await sent.requests[0]?.json()).toEqual({ format: "COOKIE_FORMAT_JSON", text: "[]" });
    app.dispose();
  });

  it("sends an import once, and disables the form while it runs", async () => {
    const sent = hold("post", IMPORT);
    const app = renderApp("/sources/1001?tab=cookies");
    const { dialog, field } = await openImport();
    await paste(field, NETSCAPE);
    const form = dialog.querySelector("form") as HTMLFormElement;
    fireEvent.submit(form);
    fireEvent.submit(form);

    expect(within(dialog).getByRole("button", { name: "Importing…" })).toBeDisabled();
    expect(field).toBeDisabled();
    expect(within(dialog).getByLabelText(/from a file/)).toBeDisabled();
    sent.release();
    await within(dialog).findByText(/Imported 2 cookies/);
    expect(sent.requests).toHaveLength(1);
    app.dispose();
  });

  it("doesn't import before it is known whether the jar is shared", async () => {
    const list = hold("get", LIST);
    const app = renderApp("/sources/1001?tab=cookies");
    await userEvent.click(await screen.findByRole("button", { name: "Import cookies" }));
    const dialog = await screen.findByRole("dialog");
    await paste(within(dialog).getByRole("textbox", { name: "Cookies" }), NETSCAPE);
    expect(within(dialog).getByText(/Checking whether this source's cookie jar is shared/)).toBeInTheDocument();
    expect(within(dialog).getByRole("button", { name: "Import" })).toBeDisabled();

    list.release();
    await waitFor(() => expect(within(dialog).getByRole("button", { name: "Import" })).toBeEnabled());
    app.dispose();
  });

  it("says when it couldn't be checked, and shows the shared jar the import answers with", async () => {
    const db = createDb();
    db.assignments.set("1001", "via-proxy");
    server.resetHandlers(...createHandlers(db));
    server.use(http.get(LIST, () => grpcError("UNAVAILABLE", "the list failed")));
    const app = renderApp("/sources/1001?tab=cookies");
    const { dialog, field } = await openImport();
    expect(within(dialog).getByText(/couldn't be checked whether/)).toBeInTheDocument();
    await paste(field, NETSCAPE);
    await click(dialog, "Import");
    expect(await within(dialog).findByText(/took them/)).toHaveTextContent("The shared jar shared-example");
    app.dispose();
  });

  it.each(["Cancel", "Close"])("reports an import on the page when its dialog is left by %s", async (button) => {
    const sent = hold("post", IMPORT);
    const app = renderApp("/sources/1001?tab=cookies");
    const { dialog, field } = await openImport();
    await paste(field, NETSCAPE);
    await click(dialog, "Import");
    await click(dialog, button);
    await noDialog();
    sent.release();
    expect(await screen.findByText("Imported 2 cookies. Skipped 2.")).toBeInTheDocument();
    app.dispose();
  });

  it("reports a failed import on the page when its dialog is already closed", async () => {
    let release = () => {};
    const gate = new Promise<void>((resolve) => {
      release = resolve;
    });
    server.use(
      http.post(IMPORT, async () => {
        await gate;
        return grpcError("INVALID_ARGUMENT", "the import failed");
      }),
    );
    const app = renderApp("/sources/1001?tab=cookies");
    const { dialog, field } = await openImport();
    await paste(field, NETSCAPE);
    await click(dialog, "Import");
    // The browser closing the dialog itself, as on a repeated Escape.
    dialog.removeAttribute("open");
    fireEvent(dialog, new Event("close"));
    await noDialog();
    release();
    expect(await screen.findByRole("alert")).toHaveTextContent("the import failed");
    app.dispose();
  });

  it("leaves another dialog open when a clear finishes after its own was closed", async () => {
    const sent = hold("delete", LIST);
    const app = renderApp("/sources/1001?tab=cookies");
    await userEvent.click(await screen.findByRole("button", { name: "Clear cookies" }));
    const clearing = await screen.findByRole("dialog");
    await click(clearing, "Clear all cookies");
    expect(within(clearing).getByRole("button", { name: "Working…" })).toBeDisabled();
    await click(clearing, "Cancel");

    const { field } = await openImport();
    await paste(field, NETSCAPE);
    sent.release();
    expect(await screen.findByText("Removed 2 cookies.")).toBeInTheDocument();
    expect(screen.getByRole("dialog")).toBeInTheDocument();
    expect(field).toHaveValue(NETSCAPE);
    app.dispose();
  });

  it("shows a failed clear in its dialog", async () => {
    server.use(http.delete(LIST, () => grpcError("UNAVAILABLE", "the clear failed")));
    const app = renderApp("/sources/1001?tab=cookies");
    await userEvent.click(await screen.findByRole("button", { name: "Clear cookies" }));
    const dialog = await screen.findByRole("dialog");
    await click(dialog, "Clear all cookies");
    expect(await within(dialog).findByRole("alert")).toHaveTextContent("the clear failed");
    expect(screen.getAllByRole("alert")).toHaveLength(1);
    app.dispose();
  });

  it("shows a failed clear on the page when its dialog was closed, even after opening another", async () => {
    let release = () => {};
    const gate = new Promise<void>((resolve) => {
      release = resolve;
    });
    server.use(
      http.delete(LIST, async () => {
        await gate;
        return grpcError("UNAVAILABLE", "the clear failed");
      }),
    );
    const app = renderApp("/sources/1001?tab=cookies");
    await userEvent.click(await screen.findByRole("button", { name: "Clear cookies" }));
    const dialog = await screen.findByRole("dialog");
    await click(dialog, "Clear all cookies");
    await click(dialog, "Cancel");
    await openImport();
    release();
    expect(await screen.findByRole("alert")).toHaveTextContent("the clear failed");
    app.dispose();
  });

  it("reads a chosen file into the field, and empties it after the import", async () => {
    const app = renderApp("/sources/1001?tab=cookies");
    const { dialog, field } = await openImport();
    const input = within(dialog).getByLabelText<HTMLInputElement>(/from a file/);
    await userEvent.upload(input, new File([NETSCAPE], "cookies.txt", { type: "text/plain" }));
    await waitFor(() => expect(field).toHaveValue(NETSCAPE));

    await click(dialog, "Import");
    await within(dialog).findByText(/Imported 2 cookies/);
    expect(field).toHaveValue("");
    app.dispose();
  });

  it("doesn't read a file over 1 MiB, and says why", async () => {
    const app = renderApp("/sources/1001?tab=cookies");
    const { dialog, field } = await openImport();
    const input = within(dialog).getByLabelText<HTMLInputElement>(/from a file/);
    const file = new File(["x".repeat(1024 * 1024 + 1)], "cookies.txt", { type: "text/plain" });
    let reads = 0;
    file.text = async () => {
      reads += 1;
      return "";
    };
    await userEvent.upload(input, file);
    expect(within(dialog).getByRole("alert")).toHaveTextContent("larger than 1 MiB");
    expect(reads).toBe(0);
    expect(field).toHaveValue("");
    expect(input.value).toBe("");
    app.dispose();
  });
});
