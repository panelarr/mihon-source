// SPDX-License-Identifier: GPL-3.0-or-later

import { screen, waitFor, within } from "@testing-library/react";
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
  return { dialog, field: within(dialog).getByRole("textbox", { name: "Cookies" }) };
}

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
    expect(screen.getByText(/No other installed source uses this jar/)).toBeInTheDocument();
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
    expect(within(dialog).getByText(/1 entry has no cookie name/)).toBeInTheDocument();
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
    expect(await screen.findByText(/Also used by Sample Comics/)).toBeInTheDocument();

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
});
