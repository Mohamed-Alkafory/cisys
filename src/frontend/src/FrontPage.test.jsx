/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

import React from "react";
import "./i18n";
import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import FrontPage from "./FrontPage";

afterEach(cleanup);

const stats = {
  projects: 2,
  builds: 12,
  passed: 10,
  failed: 2,
  running: 0,
  buildsLast7Days: 4,
  successRate: 10 / 12,
  lastBuildAt: null,
};

const projects = [
  {
    id: 1,
    name: "alpha",
    lastBuild: {
      id: 12,
      number: 12,
      status: "PASSED",
      branch: "main",
      finishedAt: "2026-12-01T10:00:30Z",
    },
  },
  { id: 2, name: "beta", privateRepository: true, lastBuild: null },
];

function buildPage(page, total = 12) {
  const first = total - (page - 1) * 10;
  const count = Math.max(0, Math.min(10, first));
  return {
    page,
    pageSize: 10,
    total,
    builds: Array.from({ length: count }, (_, i) => ({
      id: first - i,
      number: first - i,
      projectName: "alpha",
      status: "PASSED",
      branch: "main",
      trigger: "MANUAL",
      revision: "0123456789abcdef",
      startedAt: "2026-12-01T10:00:00Z",
      finishedAt: "2026-12-01T10:00:30Z",
    })),
  };
}

function loader(total = 12, base = "/public") {
  return vi.fn(async (path) => {
    if (path === "/stats/public" || path === "/home/stats") return stats;
    if (path === `${base}/projects`) return projects;
    const page = Number(new URL(path, "http://x").searchParams.get("page"));
    return buildPage(page, total);
  });
}

describe("FrontPage", () => {
  it("shows the statistics bar, the public projects and the latest builds", async () => {
    const load = loader();
    render(<FrontPage load={load} />);

    expect(
      await screen.findByText("Public projects", { selector: "span" }),
    ).toBeTruthy();
    expect(await screen.findByRole("link", { name: "beta" })).toBeTruthy();
    expect(screen.getByText("No builds")).toBeTruthy();
    // Every project on the public page is public, so it shows no visibility icons.
    expect(screen.queryByRole("img", { name: /Public|Private/ })).toBeNull();
    expect(await screen.findByRole("link", { name: "#3" })).toBeTruthy();
    // Newest first, ten to a page.
    const rows = screen.getByRole("table").querySelectorAll("tbody tr");
    expect(rows.length).toBe(10);
    expect(rows[0].textContent).toContain("#12");
    expect(screen.getByText("Page 1 of 2")).toBeTruthy();
  });

  it("pages through the builds", async () => {
    const load = loader();
    render(<FrontPage load={load} />);

    await screen.findByText("Page 1 of 2");
    expect(screen.getByRole("button", { name: "Previous page" }).disabled).toBe(
      true,
    );
    fireEvent.click(screen.getByRole("button", { name: "Next page" }));
    expect(await screen.findByText("Page 2 of 2")).toBeTruthy();
    expect(load).toHaveBeenCalledWith("/public/builds?page=2");
    expect(screen.getByRole("table").querySelectorAll("tbody tr").length).toBe(
      2,
    );
    expect(screen.getByRole("button", { name: "Next page" }).disabled).toBe(
      true,
    );
  });

  it("has no pager with ten builds or fewer", async () => {
    render(<FrontPage load={loader(10)} />);

    expect(await screen.findByRole("link", { name: "#10" })).toBeTruthy();
    expect(screen.queryByRole("button", { name: "Next page" })).toBeNull();
  });

  it("opens projects and builds in the app", async () => {
    const onOpenProject = vi.fn();
    const onOpenBuild = vi.fn();
    render(
      <FrontPage
        load={loader()}
        onOpenProject={onOpenProject}
        onOpenBuild={onOpenBuild}
      />,
    );

    fireEvent.click(await screen.findByRole("link", { name: "beta" }));
    expect(onOpenProject).toHaveBeenCalledWith("beta");
    fireEvent.click(await screen.findByRole("link", { name: "#5" }));
    expect(onOpenBuild).toHaveBeenCalledWith("alpha", "main", 5);
  });

  it("covers the signed-in user's own projects, private ones marked", async () => {
    const load = loader(12, "/home");
    render(<FrontPage scope="mine" load={load} />);

    expect(await screen.findByRole("link", { name: "beta" })).toBeTruthy();
    expect(screen.getByRole("heading", { name: "My projects" })).toBeTruthy();
    expect(screen.getByText("Projects", { selector: "span" })).toBeTruthy();
    expect(screen.getByRole("img", { name: "Private" })).toBeTruthy();
    expect(screen.getByRole("img", { name: "Public" })).toBeTruthy();
    expect(await screen.findByText("Page 1 of 2")).toBeTruthy();
    expect(load).toHaveBeenCalledWith("/home/stats");
    expect(load).toHaveBeenCalledWith("/home/builds?page=1");
    expect(load).not.toHaveBeenCalledWith("/public/projects");
  });

  it("says when the statistics cannot be loaded", async () => {
    const load = vi.fn(async (path) => {
      if (path === "/stats/public") throw new Error("down");
      if (path === "/public/projects") return [];
      return buildPage(1, 0);
    });
    render(<FrontPage load={load} />);
    expect(
      await screen.findByText("Statistics are unavailable right now."),
    ).toBeTruthy();
  });
});
