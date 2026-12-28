// SPDX-License-Identifier: GPL-3.0-or-later

import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse, http } from "msw";
import { describe, expect, it } from "vitest";
import type { JsonObject, SearchRequest } from "../api/types";
import { createDb, createHandlers } from "../mocks/handlers";
import { renderApp } from "../test/render";
import { server } from "../test/setup";
import { sortAvailable } from "./StoresPage";

describe("sources", () => {
  it("lists sources and filters them by language and name", async () => {
    const app = renderApp("/sources");
    expect(await screen.findByRole("link", { name: "Sample Comics" })).toBeInTheDocument();
    expect(screen.getAllByRole("link", { name: "Example Source" })).toHaveLength(2);

    await userEvent.selectOptions(screen.getByLabelText("Language"), "fr");
    await waitFor(() => expect(screen.queryByRole("link", { name: "Sample Comics" })).not.toBeInTheDocument());
    expect(screen.getAllByRole("link", { name: "Example Source" })).toHaveLength(1);

    await userEvent.selectOptions(screen.getByLabelText("Language"), "");
    await userEvent.type(screen.getByLabelText("Name or ID"), "nothing like this");
    expect(await screen.findByText("No source matches the filter.")).toBeInTheDocument();
    app.dispose();
  });

  it("clears the search with the × button and with Escape", async () => {
    const app = renderApp("/sources");
    await screen.findByRole("link", { name: "Sample Comics" });
    const field = screen.getByLabelText("Name or ID");
    expect(screen.queryByRole("button", { name: "Clear search" })).not.toBeInTheDocument();

    await userEvent.type(field, "nothing like this");
    expect(await screen.findByText("No source matches the filter.")).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Clear search" }));
    await waitFor(() => expect(field).toHaveValue(""));
    expect(field).toHaveFocus();
    expect(await screen.findByRole("link", { name: "Sample Comics" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Clear search" })).not.toBeInTheDocument();

    await userEvent.type(field, "sample");
    await waitFor(() => expect(screen.queryByRole("link", { name: "Example Source" })).not.toBeInTheDocument());
    await userEvent.keyboard("{Escape}");
    await waitFor(() => expect(field).toHaveValue(""));
    expect(await screen.findAllByRole("link", { name: "Example Source" })).toHaveLength(2);
    app.dispose();
  });

  it("shows an empty state without sources", async () => {
    server.use(http.get("*/v1/sources", () => HttpResponse.json({})));
    const app = renderApp("/sources");
    expect(await screen.findByText(/No sources yet/)).toBeInTheDocument();
    app.dispose();
  });

  it("browses popular with paging, and shows tabs by capability", async () => {
    const app = renderApp("/sources/1001");
    expect(await screen.findByText(/\(Example 1\)$/)).toBeInTheDocument();
    for (const tab of ["Popular", "Latest", "Search", "Settings"]) {
      expect(screen.getByRole("tab", { name: tab })).toBeInTheDocument();
    }
    await userEvent.click(screen.getByRole("button", { name: "Load more" }));
    expect(await screen.findByText(/\(Example 21\)$/)).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Load more" }));
    expect(await screen.findByText("No more pages.")).toBeInTheDocument();
    app.dispose();
  });

  it("shows source health and runs a check", async () => {
    const list = renderApp("/sources");
    const failing = (await screen.findByText("Fake Webview Source")).closest("tr") as HTMLElement;
    expect(within(failing).getByText("Failing: needs webview")).toBeInTheDocument();
    expect(
      within(screen.getByText("Sample Comics").closest("tr") as HTMLElement).getByText("Checks off"),
    ).toBeInTheDocument();
    list.dispose();

    const app = renderApp("/sources/1001");
    await userEvent.click(await screen.findByRole("button", { name: "Check now" }));
    expect(await screen.findByText("20 series")).toBeInTheDocument();
    expect(screen.getByText("image/webp, 65536 bytes read")).toBeInTheDocument();
    app.dispose();
  });

  it("hides Latest and Settings for sources without them", async () => {
    const app = renderApp("/sources/2001");
    await screen.findByRole("heading", { name: "Sample Comics" });
    expect(screen.queryByRole("tab", { name: "Latest" })).not.toBeInTheDocument();
    expect(screen.queryByRole("tab", { name: "Settings" })).not.toBeInTheDocument();
    app.dispose();
  });

  it("shows no browser notice for a source without the needs-webview capability", async () => {
    // The service leaves the capability out once a browser is configured.
    server.use(
      http.get("*/v1/sources/3001", () =>
        HttpResponse.json({ source: { id: "3001", name: "Fake Webview Source", lang: "all" } }),
      ),
    );
    const app = renderApp("/sources/3001");
    await screen.findByRole("heading", { name: "Fake Webview Source" });
    expect(screen.queryByText(/needs a browser engine/)).not.toBeInTheDocument();
    app.dispose();
  });

  it("shows the API's error for a failing source", async () => {
    const app = renderApp("/sources/3001");
    expect(await screen.findByRole("alert")).toHaveTextContent("SOURCE_DOWN: the upstream answered HTTP 503");
    expect(screen.getByText(/needs a browser engine/)).toBeInTheDocument();
    app.dispose();
  });

  it("searches with only the changed filters", async () => {
    let body: SearchRequest | null = null;
    server.use(
      http.post("*/v1/sources/:id/search", async ({ request }) => {
        body = (await request.json()) as SearchRequest;
        return HttpResponse.json({ series: [{ key: "/series/1001-7", title: "Found Example" }], hasNextPage: false });
      }),
    );
    const app = renderApp("/sources/1001?tab=search");
    await userEvent.type(await screen.findByLabelText("Query"), "garden");
    await userEvent.click(await screen.findByLabelText("Completed only"));
    await userEvent.selectOptions(screen.getByLabelText("Status"), "Completed");
    await userEvent.click(screen.getByText("Genres"));
    await userEvent.selectOptions(screen.getByLabelText("Comedy"), "Exclude");
    expect(screen.getByText("(3 changed)")).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Search" }));

    expect(await screen.findByText("Found Example")).toBeInTheDocument();
    expect(body).toEqual({
      page: 1,
      query: "garden",
      filters: [
        { path: [2], checkbox: true },
        { path: [4], select: 2 },
        { path: [6, 1], triState: "TRI_STATE_EXCLUDE" },
      ],
    });
    app.dispose();
  });

  it("saves only changed settings and shows validation errors", async () => {
    let patched: JsonObject | null = null;
    const app = renderApp("/sources/1001?tab=settings");
    const mirror = await screen.findByLabelText("Mirror host");
    expect(screen.getByLabelText("Image quality")).toHaveDisplayValue("High");
    expect(screen.getByLabelText("English")).toBeChecked();

    await userEvent.type(mirror, "http://mirror.example");
    await userEvent.click(screen.getByRole("button", { name: "Save" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("mirror: must start with https://");

    server.events.on("request:start", async ({ request }) => {
      if (request.method === "PATCH") patched = (await request.clone().json()) as JsonObject;
    });
    await userEvent.clear(mirror);
    await userEvent.type(mirror, "https://mirror.example");
    await userEvent.click(screen.getByLabelText("French"));
    await userEvent.click(screen.getByRole("button", { name: "Save" }));
    expect(await screen.findByText("Saved.")).toBeInTheDocument();
    server.events.removeAllListeners();
    expect(patched).toEqual({ values: { mirror: "https://mirror.example", languages: ["en", "fr"] } });
    app.dispose();
  });

  it("shows series details, chapters and a chapter's pages", async () => {
    const app = renderApp("/sources/1001/series?key=%2Fseries%2F1001-4");
    expect(await screen.findByRole("heading", { name: /\(Example 4\)$/ })).toBeInTheDocument();
    expect(screen.getByText("A. Example")).toBeInTheDocument();
    await userEvent.click(await screen.findByRole("link", { name: "Chapter 12" }));
    expect(await screen.findByRole("heading", { name: "Chapter preview" })).toBeInTheDocument();
    expect(await screen.findAllByRole("img", { name: /^Page \d$/ })).toHaveLength(6);
    app.dispose();
  });
});

describe("extensions", () => {
  it("narrows a multi-language extension to some languages", async () => {
    const db = createDb();
    server.resetHandlers(...createHandlers(db));
    const app = renderApp("/extensions");
    const card = (await screen.findByRole("heading", { name: "Example Source" })).closest("article") as HTMLElement;
    await userEvent.click(within(card).getByText("Languages: all"));
    expect(within(card).getByText(/tick them to keep multi-language sources/)).toBeInTheDocument();
    await userEvent.click(within(card).getByRole("checkbox", { name: /^en/ }));
    await userEvent.click(within(card).getByRole("button", { name: "Save languages" }));
    await waitFor(() => expect(db.extensions.find((e) => e.name === "Example Source")?.enabledLangs).toEqual(["fr"]));
    expect(await within(card).findByText(/not listed \(language off\)/)).toBeInTheDocument();
    app.dispose();
  });

  it("lists extensions with load errors and installs by URL", async () => {
    const app = renderApp("/extensions");
    expect(await screen.findByText(/Unsupported extensions-lib version 1.2/)).toBeInTheDocument();
    await userEvent.type(screen.getByLabelText("URL of a .jar or .apk"), "https://example.com/new-thing.jar");
    await userEvent.click(screen.getByRole("button", { name: "Install" }));
    expect(await screen.findByText(/Installed Installed newthing 1.0.0/)).toBeInTheDocument();
    expect(await screen.findByRole("heading", { name: "Installed newthing" })).toBeInTheDocument();
    app.dispose();
  });

  it("shows why a reload failed and uninstalls with data", async () => {
    let url = "";
    server.events.on("request:start", ({ request }) => {
      if (request.method === "DELETE") url = request.url;
    });
    const app = renderApp("/extensions");
    const card = (await screen.findByRole("heading", { name: "Broken Example" })).closest("article") as HTMLElement;
    await userEvent.click(within(card).getByRole("button", { name: "Reload" }));
    expect(await within(card).findByRole("alert")).toHaveTextContent("Reload: Unsupported extensions-lib");
    await userEvent.click(within(card).getByRole("button", { name: "Uninstall" }));
    const dialog = await screen.findByRole("dialog");
    await userEvent.click(within(dialog).getByLabelText(/delete the sources' settings/));
    await userEvent.click(within(dialog).getByRole("button", { name: "Uninstall" }));
    await waitFor(() => expect(screen.queryByRole("heading", { name: "Broken Example" })).not.toBeInTheDocument());
    server.events.removeAllListeners();
    expect(url).toMatch(/\/v1\/admin\/extensions\/eu\.example\.extension\.broken\?deleteData=true$/);
    app.dispose();
  });
});

describe("stores", () => {
  it("lists stores with their errors", async () => {
    const app = renderApp("/stores");
    expect(await screen.findByRole("heading", { name: /Example Store/ })).toBeInTheDocument();
    expect(screen.getByText(/HTTP 503 from legacy.example.org/)).toBeInTheDocument();
    app.dispose();
  });

  it("shows available extensions with updates and content warnings, and installs", async () => {
    const app = renderApp("/stores?view=available");
    expect(await screen.findByRole("button", { name: "Update" })).toBeInTheDocument();
    const adult = screen.getByText("Adult Example").closest("tr") as HTMLElement;
    expect(within(adult).getByText("NSFW")).toBeInTheDocument();
    expect(
      within(screen.getByText("Old Example").closest("tr") as HTMLElement).getByText("Unsupported lib version"),
    ).toBeInTheDocument();

    const demo = screen.getByText("Demo Reader").closest("tr") as HTMLElement;
    expect(within(demo).getByText("Not installed")).toBeInTheDocument();
    await userEvent.click(within(demo).getByRole("button", { name: "Install" }));
    await waitFor(() => expect(within(demo).getByText("Installed")).toBeInTheDocument());
    expect(within(demo).queryByRole("button", { name: "Install" })).not.toBeInTheDocument();
    // The format is a detail of the version, not a state.
    expect(within(demo).getByText(/lib 1\.\d/)).toBeInTheDocument();

    await userEvent.click(screen.getByLabelText("Updates only"));
    await waitFor(() => expect(screen.queryByText("Demo Reader")).not.toBeInTheDocument());
    expect(screen.getByText("Example Source")).toBeInTheDocument();
    app.dispose();
  });
});

describe("available extension order", () => {
  const names = () =>
    screen
      .getAllByRole("row")
      .slice(1)
      .map((row) => within(row).getAllByRole("cell")[0]?.textContent ?? "");

  it("puts updates first, then installed, then sorts by name, under every filter", async () => {
    const db = createDb();
    const base = db.available.find((ext) => ext.name === "Demo Reader");
    if (!base) throw new Error("mock data changed");
    const ext = (name: string, extra: Partial<typeof base>) => ({
      ...base,
      pkgName: `eu.example.extension.${name.toLowerCase().replace(" ", "")}`,
      name,
      sources: [{ id: name, name, lang: "en" }],
      ...extra,
    });
    db.available = [
      ext("Zeta Installed", { installed: true }),
      ext("Alpha New", {}),
      ext("Yankee Update", { installed: true, updateAvailable: true }),
      ext("Bravo Installed", { installed: true }),
      ext("Xray Update", { installed: true, updateAvailable: true }),
    ];
    server.resetHandlers(...createHandlers(db));
    const app = renderApp("/stores?view=available");
    await screen.findByText("Alpha New");
    const order = names();
    expect(order).toHaveLength(5);
    for (const [i, name] of [
      "Xray Update",
      "Yankee Update",
      "Bravo Installed",
      "Zeta Installed",
      "Alpha New",
    ].entries()) {
      expect(order[i]).toContain(name);
    }

    // A search keeps the same order among what is left.
    await userEvent.type(screen.getByLabelText("Search"), "n");
    await waitFor(() => expect(screen.queryByText("Xray Update")).not.toBeInTheDocument());
    const filtered = names();
    expect(filtered).toHaveLength(4);
    for (const [i, name] of ["Yankee Update", "Bravo Installed", "Zeta Installed", "Alpha New"].entries()) {
      expect(filtered[i]).toContain(name);
    }
    app.dispose();
  });
});

describe("sortAvailable", () => {
  it("keeps the given order for entries that compare equal", () => {
    const sorted = sortAvailable([
      { pkgName: "first", name: "Same", installed: true },
      { pkgName: "second", name: "Same", installed: true },
    ]);
    expect(sorted.map((ext) => ext.pkgName)).toEqual(["first", "second"]);
  });
});

describe("clients", () => {
  it("creates a client and shows its key once", async () => {
    const app = renderApp("/clients");
    await screen.findByText("panelarr-server");
    await userEvent.click(screen.getByRole("button", { name: "New client" }));
    const dialog = await screen.findByRole("dialog");
    await userEvent.type(within(dialog).getByLabelText("Name"), "my-script");
    await userEvent.click(within(dialog).getByLabelText(/sources:write/));
    await userEvent.click(within(dialog).getByRole("button", { name: "Create" }));

    const keyDialog = await screen.findByRole("dialog", { name: "Key for my-script" });
    expect(within(keyDialog).getByText(/won't be shown again/)).toBeInTheDocument();
    expect(within(keyDialog).getByTestId("api-key").textContent).toMatch(/^msk_/);
    await userEvent.click(within(keyDialog).getByRole("button", { name: "I've copied it" }));
    expect(screen.queryByTestId("api-key")).not.toBeInTheDocument();
    expect(await screen.findByText("my-script")).toBeInTheDocument();
    app.dispose();
  });

  it("rotates a key", async () => {
    const app = renderApp("/clients");
    const row = (await screen.findByText("backup-script")).closest("tr") as HTMLElement;
    await userEvent.click(within(row).getByRole("button", { name: "Rotate key" }));
    await userEvent.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Rotate key" }));
    expect(await screen.findByRole("dialog", { name: "New key for backup-script" })).toBeInTheDocument();
    app.dispose();
  });
});

describe("integrations", () => {
  it("shows solvers, profiles and where each source's settings come from", async () => {
    const app = renderApp("/integrations");
    expect(await screen.findByText("Main solver")).toBeInTheDocument();
    expect(await screen.findByText("password stored")).toBeInTheDocument();
    expect(await screen.findByText("Pushed by host")).toBeInTheDocument();
    expect(screen.getByText("host-pushed-example")).toBeInTheDocument();
    expect(screen.getAllByText("Assigned").length).toBeGreaterThan(0);
    app.dispose();
  });

  it("keeps the stored proxy password when the field is left empty", async () => {
    let body: JsonObject | null = null;
    server.events.on("request:start", async ({ request }) => {
      if (request.method === "PUT") body = (await request.clone().json()) as JsonObject;
    });
    const app = renderApp("/integrations");
    const row = (await screen.findByText("via-proxy")).closest("tr") as HTMLElement;
    await userEvent.click(within(row).getByRole("button", { name: "Edit" }));
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByPlaceholderText("Leave empty to keep")).toHaveValue("");
    await userEvent.click(within(dialog).getByRole("button", { name: "Save" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    server.events.removeAllListeners();
    expect(body).toMatchObject({
      id: "via-proxy",
      proxy: { url: "socks5://proxy.example:1080", username: "example-user" },
    });
    expect((body as unknown as { proxy: JsonObject }).proxy).not.toHaveProperty("password");
    app.dispose();
  });

  it("flags a solver no profile uses and puts it on the default profile", async () => {
    const db = createDb();
    db.solvers = [
      ...db.solvers,
      { id: "spare", name: "Spare solver", type: "SOLVER_TYPE_BYPARR", url: "http://spare:8191" },
    ];
    server.resetHandlers(...createHandlers(db));
    const app = renderApp("/integrations");
    const row = (await screen.findByText("Spare solver")).closest("tr") as HTMLElement;
    expect(await within(row).findByText("Not used by any profile")).toBeInTheDocument();
    await userEvent.click(within(row).getByRole("button", { name: "Use for all sources" }));
    await waitFor(() => expect(db.profiles.find((p) => p.id === db.defaultProfileId)?.solverId).toBe("spare"));
    await waitFor(() => expect(within(row).queryByText("Not used by any profile")).not.toBeInTheDocument());
    app.dispose();
  });

  it("shows the browser service and tests it", async () => {
    const db = createDb();
    server.resetHandlers(...createHandlers(db));
    const app = renderApp("/integrations");
    const section = (await screen.findByRole("heading", { name: "Browser service" })).closest("section") as HTMLElement;
    expect(await within(section).findByText("Up")).toBeInTheDocument();
    expect(within(section).getByText("HeadlessChrome/140.0.0.0")).toBeInTheDocument();
    expect(within(section).getByText("1 of 2")).toBeInTheDocument();
    await userEvent.click(within(section).getByRole("button", { name: "Test" }));
    expect(await within(section).findByText("Test passed")).toBeInTheDocument();
    expect(within(section).getByRole("status")).toHaveTextContent("opened a page and ran a script");
    app.dispose();
  });

  it("shows a browser that is down", async () => {
    const db = createDb();
    db.browser = {
      ...db.browser,
      up: false,
      product: "",
      pagesOpen: 0,
      error: "can't reach the browser: Connection refused",
    };
    server.resetHandlers(...createHandlers(db));
    const app = renderApp("/integrations");
    const section = (await screen.findByRole("heading", { name: "Browser service" })).closest("section") as HTMLElement;
    expect(await within(section).findByText("Down")).toBeInTheDocument();
    expect(within(section).getByText("can't reach the browser: Connection refused")).toBeInTheDocument();
    await userEvent.click(within(section).getByRole("button", { name: "Test" }));
    expect(await within(section).findByText("Test failed")).toBeInTheDocument();
    app.dispose();
  });

  it("explains how to set up a browser when none is configured", async () => {
    const db = createDb();
    db.browser = { configured: false };
    server.resetHandlers(...createHandlers(db));
    const app = renderApp("/integrations");
    const section = (await screen.findByRole("heading", { name: "Browser service" })).closest("section") as HTMLElement;
    expect(await within(section).findByText("Not configured")).toBeInTheDocument();
    expect(within(section).queryByRole("button", { name: "Test" })).not.toBeInTheDocument();
    app.dispose();
  });

  it("tests an address, saves it, turns the browser off and goes back to the environment's", async () => {
    const db = createDb();
    server.resetHandlers(...createHandlers(db));
    const app = renderApp("/integrations");
    const section = (await screen.findByRole("heading", { name: "Browser service" })).closest("section") as HTMLElement;
    const input = await within(section).findByLabelText("Browser address");
    expect(input).toHaveValue("");
    expect(within(section).getByText(/From MIHON_WEBVIEW_URL: http:\/\/webview.example:9222/)).toBeInTheDocument();
    const reset = within(section).getByRole("button", { name: "Use MIHON_WEBVIEW_URL" });
    expect(reset).toBeDisabled();
    expect(within(section).getByRole("button", { name: "Test address" })).toBeDisabled();

    await userEvent.type(input, "http://down.example:9222");
    await userEvent.click(within(section).getByRole("button", { name: "Test address" }));
    expect(await within(section).findByText("Address doesn't work")).toBeInTheDocument();
    // Trying it changed nothing.
    expect(db.browser.url).toBe("http://webview.example:9222");

    await userEvent.clear(input);
    await userEvent.type(input, "http://other.example:9222{Enter}");
    expect(await within(section).findByText("Saved.")).toBeInTheDocument();
    expect(within(section).queryByText("Address doesn't work")).not.toBeInTheDocument();
    expect(within(section).getByText(/Set here/)).toBeInTheDocument();
    expect(input).toHaveValue("http://other.example:9222");
    expect(db.browser.url).toBe("http://other.example:9222");

    await userEvent.click(within(section).getByRole("button", { name: "Turn off" }));
    expect(await within(section).findByText(/Turned off here/)).toBeInTheDocument();
    expect(within(section).getByText("Not configured")).toBeInTheDocument();
    expect(input).toHaveValue("");
    expect(input).toHaveFocus();
    expect(within(section).getByRole("button", { name: "Turn off" })).toBeDisabled();

    await userEvent.click(reset);
    expect(await within(section).findByText(/From MIHON_WEBVIEW_URL/)).toBeInTheDocument();
    expect(within(section).getByText("Up")).toBeInTheDocument();
    app.dispose();
  });

  it("keeps the keyboard focus on Test address while it runs", async () => {
    let release = () => {};
    const held = new Promise<void>((resolve) => {
      release = resolve;
    });
    server.use(
      http.post("*/admin/browser/test", async () => {
        await held;
        return HttpResponse.json({ ok: true, message: "opened a page and ran a script" });
      }),
    );
    const app = renderApp("/integrations");
    const section = (await screen.findByRole("heading", { name: "Browser service" })).closest("section") as HTMLElement;
    await userEvent.type(await within(section).findByLabelText("Browser address"), "http://other.example:9222");
    await userEvent.click(within(section).getByRole("button", { name: "Test address" }));
    const running = await within(section).findByRole("button", { name: "Testing…" });
    expect(running).toBeEnabled();
    expect(running).toHaveAttribute("aria-disabled", "true");
    expect(running).toHaveFocus();
    release();
    expect(await within(section).findByText("Address works")).toBeInTheDocument();
    expect(within(section).getByRole("button", { name: "Test address" })).toHaveFocus();
    app.dispose();
  });

  it("keeps the address as it is while it's being saved", async () => {
    let release = () => {};
    const held = new Promise<void>((resolve) => {
      release = resolve;
    });
    server.use(
      http.put("*/admin/browser", async () => {
        await held;
        return HttpResponse.json({ browser: { configured: false, addressSource: "BROWSER_ADDRESS_SOURCE_STORED" } });
      }),
    );
    const app = renderApp("/integrations");
    const section = (await screen.findByRole("heading", { name: "Browser service" })).closest("section") as HTMLElement;
    const input = await within(section).findByLabelText("Browser address");
    await userEvent.type(input, "http://other.example:9222{Enter}");
    await within(section).findByRole("button", { name: "Saving…" });
    await userEvent.type(input, "3");
    expect(input).toHaveValue("http://other.example:9222");
    expect(within(section).getByRole("button", { name: "Saving…" })).toBeDisabled();
    release();
    expect(await within(section).findByText("Saved.")).toBeInTheDocument();
    expect(input).not.toHaveAttribute("readonly");
    app.dispose();
  });

  it("shows why an address is refused", async () => {
    const app = renderApp("/integrations");
    const section = (await screen.findByRole("heading", { name: "Browser service" })).closest("section") as HTMLElement;
    const input = await within(section).findByLabelText("Browser address");
    await userEvent.type(input, "http://alice:secret@webview.example{Enter}");
    expect(await within(section).findByRole("alert")).toHaveTextContent("must not contain credentials");
    await userEvent.click(within(section).getByRole("button", { name: "Test address" }));
    await waitFor(() => expect(within(section).getAllByRole("alert")).toHaveLength(2));
    app.dispose();
  });

  it("ties the hint to the address field", async () => {
    const app = renderApp("/integrations");
    const section = (await screen.findByRole("heading", { name: "Browser service" })).closest("section") as HTMLElement;
    const input = await within(section).findByLabelText("Browser address");
    expect(input).toHaveAccessibleDescription(/without credentials, query or fragment/);
    app.dispose();
  });

  it.each(["Save", "Test address"])("marks an address refused on %s as invalid until it's changed", async (button) => {
    const app = renderApp("/integrations");
    const section = (await screen.findByRole("heading", { name: "Browser service" })).closest("section") as HTMLElement;
    const input = await within(section).findByLabelText("Browser address");
    await userEvent.type(input, "http://alice:secret@webview.example");
    expect(input).not.toHaveAttribute("aria-invalid");
    await userEvent.click(within(section).getByRole("button", { name: button }));
    await waitFor(() => expect(input).toHaveAttribute("aria-invalid", "true"));
    await userEvent.type(input, "x");
    expect(input).not.toHaveAttribute("aria-invalid");
    app.dispose();
  });

  it("doesn't call an address invalid when saving it failed for another reason", async () => {
    server.use(http.put("*/admin/browser", () => HttpResponse.json({ message: "can't store it" }, { status: 500 })));
    const app = renderApp("/integrations");
    const section = (await screen.findByRole("heading", { name: "Browser service" })).closest("section") as HTMLElement;
    const input = await within(section).findByLabelText("Browser address");
    await userEvent.type(input, "http://webview.example:9222{Enter}");
    expect(await within(section).findByRole("alert")).toHaveTextContent("can't store it");
    expect(input).not.toHaveAttribute("aria-invalid");
    app.dispose();
  });

  it("shows the API's error when a solver is still in use", async () => {
    const app = renderApp("/integrations");
    const row = (await screen.findByText("Main solver")).closest("tr") as HTMLElement;
    await userEvent.click(within(row).getByRole("button", { name: "Delete" }));
    await userEvent.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Delete solver" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("profile via-proxy still uses solver solver-main");
    app.dispose();
  });
});

describe("tabs", () => {
  const routes = [
    ["/stores", "Stores"],
    ["/stores?view=available", "Available extensions"],
    ["/sources/1001", "Popular"],
    ["/sources/1001?tab=latest", "Latest"],
    ["/sources/1001?tab=search", "Search"],
    ["/sources/1001?tab=settings", "Settings"],
    ["/extensions", "From URL"],
  ] as const;

  it.each(routes)("on %s exactly one tab per tab list is selected", async (path, selected) => {
    const app = renderApp(path);
    const lists = await screen.findAllByRole("tablist");
    for (const list of lists) {
      const tabs = within(list).getAllByRole("tab");
      expect(tabs.filter((tab) => tab.getAttribute("aria-selected") === "true")).toHaveLength(1);
    }
    expect(screen.getByRole("tab", { name: selected })).toHaveAttribute("aria-selected", "true");
    app.dispose();
  });
});

it("shows a not-found page", async () => {
  const app = renderApp("/no/such/page");
  expect(await screen.findByRole("heading", { name: "Not found" })).toBeInTheDocument();
  app.dispose();
});
