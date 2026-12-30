/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

import React from "react";
import {
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import BuildersPanel from "./BuildersPanel";

afterEach(cleanup);

const builders = [
  {
    id: 1,
    name: "builder-a",
    status: "ONLINE",
    slots: 2,
    runningBuilds: 1,
    version: "1.2.3",
    lastSeenAt: "2026-01-02T03:04:05Z",
    createdAt: "2026-01-01T03:04:05Z",
    revokedAt: null,
  },
  {
    id: 2,
    name: "builder-b",
    status: "OFFLINE",
    slots: 1,
    runningBuilds: 0,
    version: null,
    lastSeenAt: "2026-01-01T03:04:05Z",
    createdAt: "2026-01-01T03:04:05Z",
    revokedAt: null,
  },
];

function panelApi(overrides = {}) {
  return vi.fn(async (path, opts = {}) => {
    if (overrides[path]) return overrides[path](opts);
    if (path === "/builders" && !opts.method) return builders;
    throw new Error(`unexpected ${opts.method || "GET"} ${path}`);
  });
}

describe("BuildersPanel", () => {
  it("lists builders with their status and used slots", async () => {
    render(<BuildersPanel api={panelApi()} />);

    expect(await screen.findByText("builder-a")).toBeTruthy();
    expect(screen.getByText("builder-b")).toBeTruthy();
    const rowA = screen.getByText("builder-a").closest(".user-row");
    expect(within(rowA).getByText("ONLINE")).toBeTruthy();
    expect(within(rowA).getByText("1 / 2")).toBeTruthy();
    expect(
      screen.getByText(
        "2 online · 1 offline · 0 pending · 0 draining · 0 revoked",
      ),
    ).toBeTruthy();
  });

  it("uses Builders as the table header and moves the status line under the bar", async () => {
    render(<BuildersPanel api={panelApi()} />);
    await screen.findByText("builder-a");

    expect(screen.queryByText("Registered builders")).toBeNull();
    const header = document.querySelector('[data-slot="card-header"]');
    expect(header.textContent).toBe("Builders");
    expect(header.querySelector('[data-slot="badge"]')).toBeNull();

    const status = screen.getByText(
      "2 online · 1 offline · 0 pending · 0 draining · 0 revoked",
    );
    expect(status.previousElementSibling.className).toContain("border-b");
    expect(status.nextElementSibling.getAttribute("data-slot")).toBe("card");
  });

  it("shows a Local builder that cannot be edited or removed", async () => {
    render(<BuildersPanel api={panelApi()} />);
    await screen.findByText("builder-a");

    const row = screen.getByText("Local").closest(".user-row");
    expect(within(row).getByText("ONLINE")).toBeTruthy();
    expect(within(row).getByText("Runs builds on this server")).toBeTruthy();
    expect(within(row).queryAllByRole("button")).toHaveLength(0);
  });

  it("shows the add button as an icon-only control with a tooltip", async () => {
    render(<BuildersPanel api={panelApi()} />);
    await screen.findByText("builder-a");

    const add = screen.getByRole("button", { name: "Add builder" });
    expect(add.getAttribute("title")).toBe("Add builder");
    expect(add.textContent.trim()).toBe("");
    expect(add.querySelector("svg")).toBeTruthy();
  });

  it("uses icon-only buttons with tooltips in the add dialog", async () => {
    const api = panelApi({
      "/builders": (opts) =>
        opts.method === "POST"
          ? { id: 3, name: "builder-c", enrollmentToken: "tok-123" }
          : builders,
    });
    render(<BuildersPanel api={api} />);
    await screen.findByText("builder-a");
    const expectIcon = (name) => {
      const button = screen.getByRole("button", { name });
      expect(button.getAttribute("title")).toBe(name);
      expect(button.textContent.trim()).toBe("");
      expect(button.querySelector("svg")).toBeTruthy();
    };

    fireEvent.click(screen.getByRole("button", { name: "Add builder" }));
    expectIcon("Cancel");
    expectIcon("Create builder");
    expect(screen.queryByRole("button", { name: "Close" })).toBeNull();

    fireEvent.change(screen.getByLabelText("Name"), {
      target: { value: "builder-c" },
    });
    fireEvent.click(screen.getByRole("button", { name: "Create builder" }));
    await screen.findByLabelText("Enrollment token");
    expectIcon("Copy token");
    expectIcon("Done");
    expect(screen.queryByRole("button", { name: "Close" })).toBeNull();
  });

  it("creates a builder and shows its enrollment token once", async () => {
    const api = panelApi({
      "/builders": (opts) =>
        opts.method === "POST"
          ? {
              id: 3,
              name: "builder-c",
              status: "PENDING",
              slots: 1,
              enrollmentToken: "tok-123",
            }
          : builders,
    });
    render(<BuildersPanel api={api} />);
    await screen.findByText("builder-a");

    fireEvent.click(screen.getByRole("button", { name: "Add builder" }));
    fireEvent.change(screen.getByLabelText("Name"), {
      target: { value: "builder-c" },
    });
    fireEvent.change(screen.getByLabelText("Slots"), {
      target: { value: "1" },
    });
    fireEvent.click(screen.getByRole("button", { name: "Create builder" }));

    const token = await screen.findByLabelText("Enrollment token");
    expect(token.value).toBe("tok-123");
    expect(document.querySelectorAll("#builder-enrollment-token")).toHaveLength(
      1,
    );
    expect(screen.queryByText("tok-123")).toBeNull();
    expect(api).toHaveBeenCalledWith("/builders", {
      method: "POST",
      body: JSON.stringify({ name: "builder-c", slots: 1 }),
    });

    fireEvent.click(screen.getByRole("button", { name: "Done" }));
    await waitFor(() =>
      expect(screen.queryByLabelText("Enrollment token")).toBeNull(),
    );
  });

  it("keeps the add dialog open until the enrollment token arrives", async () => {
    let finishCreation;
    const pending = new Promise((resolve) => {
      finishCreation = resolve;
    });
    const api = panelApi({
      "/builders": (opts) => (opts.method === "POST" ? pending : builders),
    });
    render(<BuildersPanel api={api} />);
    await screen.findByText("builder-a");

    fireEvent.click(screen.getByRole("button", { name: "Add builder" }));
    fireEvent.change(screen.getByLabelText("Name"), {
      target: { value: "builder-c" },
    });
    fireEvent.click(screen.getByRole("button", { name: "Create builder" }));

    fireEvent.click(screen.getByRole("button", { name: "Cancel" }));
    expect(screen.getByRole("dialog")).toBeTruthy();
    fireEvent.keyDown(screen.getByLabelText("Name"), { key: "Escape" });
    expect(screen.getByRole("dialog")).toBeTruthy();
    expect(screen.getByRole("button", { name: "Cancel" }).disabled).toBe(true);

    finishCreation({ id: 3, name: "builder-c", enrollmentToken: "tok-123" });
    expect((await screen.findByLabelText("Enrollment token")).value).toBe(
      "tok-123",
    );
  });

  it("shows the recovery hint when copying the token fails", async () => {
    Object.defineProperty(navigator, "clipboard", {
      value: {
        writeText: vi.fn(async () => {
          throw new Error("denied");
        }),
      },
      configurable: true,
    });
    const api = panelApi({
      "/builders": (opts) =>
        opts.method === "POST"
          ? {
              id: 3,
              name: "builder-c",
              status: "PENDING",
              slots: 1,
              enrollmentToken: "tok-123",
            }
          : builders,
    });
    render(<BuildersPanel api={api} />);
    await screen.findByText("builder-a");

    fireEvent.click(screen.getByRole("button", { name: "Add builder" }));
    fireEvent.change(screen.getByLabelText("Name"), {
      target: { value: "builder-c" },
    });
    fireEvent.click(screen.getByRole("button", { name: "Create builder" }));
    await screen.findByLabelText("Enrollment token");

    fireEvent.click(screen.getByRole("button", { name: "Copy token" }));
    expect((await screen.findByRole("alert")).textContent).toContain(
      "Unable to copy the token.",
    );
  });

  it("drains a builder after confirmation", async () => {
    const api = panelApi({
      "/builders/1/drain": () => ({ ...builders[0], status: "DRAINING" }),
    });
    render(<BuildersPanel api={api} />);
    fireEvent.click(await screen.findByLabelText("Drain builder-a"));
    fireEvent.click(await screen.findByRole("button", { name: "Drain" }));

    await waitFor(() =>
      expect(api).toHaveBeenCalledWith("/builders/1/drain", {
        method: "POST",
      }),
    );
  });

  it("deletes a builder after confirmation", async () => {
    const api = panelApi({
      "/builders/2": () => null,
    });
    render(<BuildersPanel api={api} />);
    fireEvent.click(await screen.findByLabelText("Delete builder-b"));
    fireEvent.click(await screen.findByRole("button", { name: "Delete" }));

    await waitFor(() =>
      expect(api).toHaveBeenCalledWith("/builders/2", { method: "DELETE" }),
    );
  });

  it("shows the server error when creation fails", async () => {
    const api = panelApi({
      "/builders": (opts) => {
        if (opts.method === "POST")
          throw Object.assign(new Error("A builder with this name exists"), {
            status: 409,
          });
        return builders;
      },
    });
    render(<BuildersPanel api={api} />);
    await screen.findByText("builder-a");

    fireEvent.click(screen.getByRole("button", { name: "Add builder" }));
    fireEvent.change(screen.getByLabelText("Name"), {
      target: { value: "builder-a" },
    });
    fireEvent.click(screen.getByRole("button", { name: "Create builder" }));

    expect(
      await screen.findByText("A builder with this name exists"),
    ).toBeTruthy();
  });
});
