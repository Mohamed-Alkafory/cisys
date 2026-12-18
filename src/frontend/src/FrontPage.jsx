/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

import React, { useEffect, useState } from "react";
import { useTranslation } from "react-i18next";
import {
  ChevronLeft,
  ChevronRight,
  LockKeyhole,
  LockKeyholeOpen,
} from "lucide-react";
import { Card, CardContent } from "./components/ui/card";
import { Button } from "./components/ui/button";
import PublicStats from "./PublicStats";
import BuildStatus from "./BuildStatus";
import { buildPath } from "./build-format";
import { projectPath } from "./project-paths";
import i18n, { formatDateTime } from "./i18n";

/** Follows a link in the app when a handler is given, and as a plain link otherwise. */
function AppLink({ href, onOpen, children }) {
  return (
    <a
      className="build-link"
      href={href}
      onClick={(event) => {
        if (!onOpen) return;
        event.preventDefault();
        onOpen();
      }}
    >
      {children}
    </a>
  );
}

/** Loads `path` with `load`, ignoring an answer that arrives after `path` has changed or the page has gone. */
function useLoad(load, path) {
  const [state, setState] = useState({ data: null, error: "" });
  useEffect(() => {
    let cancelled = false;
    load(path)
      .then((data) => !cancelled && setState({ data, error: "" }))
      .catch((e) => !cancelled && setState({ data: null, error: e.message }));
    return () => {
      cancelled = true;
    };
  }, [load, path]);
  // A page still loading keeps showing the previous one, so the pager does not jump.
  return state;
}

/** Where each scope reads its data: the public projects, or the signed-in user's own projects. */
const SOURCES = {
  public: {
    stats: "/stats/public",
    projects: "/public/projects",
    builds: "/public/builds",
  },
  mine: {
    stats: "/home/stats",
    projects: "/home/projects",
    builds: "/home/builds",
  },
};

function Projects({
  load,
  path,
  title,
  showVisibility,
  onOpenProject,
  onOpenBuild,
}) {
  const { t } = useTranslation();
  const { data: projects, error } = useLoad(load, path);
  return (
    <section aria-labelledby="public-projects-heading">
      <h2 id="public-projects-heading" className="report-heading">
        {title}
      </h2>
      {error ? (
        <div className="error-message" role="alert">
          {error}
        </div>
      ) : projects == null ? (
        <p className="loading-state" role="status">
          {t("publicHome.loadingProjects")}
        </p>
      ) : projects.length === 0 ? (
        <p>{t("publicHome.noProjects")}</p>
      ) : (
        <Card className="project-card builds-panel">
          <CardContent>
            <ul className="public-project-list">
              {projects.map((project) => (
                <li key={project.id}>
                  <AppLink
                    href={projectPath(project.name)}
                    onOpen={
                      onOpenProject && (() => onOpenProject(project.name))
                    }
                  >
                    {project.name}
                  </AppLink>
                  {showVisibility &&
                    (project.privateRepository ? (
                      <LockKeyhole
                        size={12}
                        className="public-project-lock text-red-600 dark:text-red-400"
                        aria-label={t("projects.privateBadge")}
                        role="img"
                      />
                    ) : (
                      <LockKeyholeOpen
                        size={12}
                        className="public-project-lock text-green-600 dark:text-green-400"
                        aria-label={t("projects.publicBadge")}
                        role="img"
                      />
                    ))}
                  {project.lastBuild ? (
                    <span className="public-project-last">
                      <AppLink
                        href={buildPath(
                          project.name,
                          project.lastBuild.branch,
                          project.lastBuild.id,
                        )}
                        onOpen={
                          onOpenBuild &&
                          (() =>
                            onOpenBuild(
                              project.name,
                              project.lastBuild.branch,
                              project.lastBuild.id,
                            ))
                        }
                      >
                        #{project.lastBuild.number}
                      </AppLink>
                      <BuildStatus status={project.lastBuild.status} />
                    </span>
                  ) : (
                    <span className="public-project-last text-muted-foreground">
                      {t("publicHome.noBuildsYet")}
                    </span>
                  )}
                </li>
              ))}
            </ul>
          </CardContent>
        </Card>
      )}
    </section>
  );
}

function LatestBuilds({ load, path, onOpenProject, onOpenBuild }) {
  const { t } = useTranslation();
  const [page, setPage] = useState(1);
  const { data, error } = useLoad(load, `${path}?page=${page}`);
  const pages = data ? Math.max(1, Math.ceil(data.total / data.pageSize)) : 1;
  return (
    <section aria-labelledby="public-builds-heading">
      <h2 id="public-builds-heading" className="report-heading">
        {t("publicHome.buildsTitle")}
      </h2>
      {error ? (
        <div className="error-message" role="alert">
          {error}
        </div>
      ) : data == null ? (
        <p className="loading-state" role="status">
          {t("publicHome.loadingBuilds")}
        </p>
      ) : data.total === 0 ? (
        <p>{t("publicHome.noBuilds")}</p>
      ) : (
        <Card className="project-card builds-panel">
          <CardContent>
            <div className="builds-table-wrap">
              <table className="builds-table">
                <thead>
                  <tr>
                    <th scope="col">
                      <span className="sr-only">{t("home.status")}</span>
                    </th>
                    <th scope="col">{t("home.build")}</th>
                    <th scope="col">{t("home.project")}</th>
                    <th scope="col">{t("home.branch")}</th>
                    <th scope="col">{t("home.started")}</th>
                  </tr>
                </thead>
                <tbody>
                  {data.builds.map((build) => (
                    <tr key={build.id}>
                      <td className="builds-status-cell">
                        <BuildStatus status={build.status} />
                      </td>
                      <td>
                        <AppLink
                          href={buildPath(
                            build.projectName,
                            build.branch,
                            build.id,
                          )}
                          onOpen={
                            onOpenBuild &&
                            (() =>
                              onOpenBuild(
                                build.projectName,
                                build.branch,
                                build.id,
                              ))
                          }
                        >
                          #{build.number}
                        </AppLink>
                      </td>
                      <td>
                        <AppLink
                          href={projectPath(build.projectName)}
                          onOpen={
                            onOpenProject &&
                            (() => onOpenProject(build.projectName))
                          }
                        >
                          {build.projectName}
                        </AppLink>
                      </td>
                      <td className="build-branch">{build.branch || "—"}</td>
                      <td>
                        {build.startedAt
                          ? formatDateTime(build.startedAt)
                          : "—"}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
            {data.total > data.pageSize && (
              <nav
                className="user-paging"
                aria-label={t("publicHome.pagerLabel")}
              >
                <Button
                  type="button"
                  size="icon"
                  variant="outline"
                  disabled={page <= 1}
                  title={t("publicHome.previousPage")}
                  aria-label={t("publicHome.previousPage")}
                  onClick={() => setPage(page - 1)}
                >
                  <ChevronLeft size={16} aria-hidden="true" />
                </Button>
                <span>{t("publicHome.pageOf", { page, pages })}</span>
                <Button
                  type="button"
                  size="icon"
                  variant="outline"
                  disabled={page >= pages}
                  title={t("publicHome.nextPage")}
                  aria-label={t("publicHome.nextPage")}
                  onClick={() => setPage(page + 1)}
                >
                  <ChevronRight size={16} aria-hidden="true" />
                </Button>
              </nav>
            )}
          </CardContent>
        </Card>
      )}
    </section>
  );
}

/**
 * The front page: the statistics bar, the projects on the left and their newest builds, ten to a
 * page, on the right. `scope` "public" covers the public projects, for visitors who are not signed
 * in; "mine" covers the projects the signed-in user can see, private ones included.
 */
export default function FrontPage({
  scope = "public",
  load,
  onOpenProject,
  onOpenBuild,
}) {
  const { t } = useTranslation();
  const source = SOURCES[scope];
  const { data: stats, error } = useLoad(load, source.stats);
  return (
    <main
      id={scope === "public" ? "public-home" : "home"}
      className="page-container"
    >
      <PublicStats
        stats={error ? null : (stats ?? undefined)}
        statsError={error ? i18n.t("app.statsUnavailable") : ""}
        projectsLabel={
          scope === "public"
            ? t("publicHome.projectsTitle")
            : t("home.projects")
        }
      />
      <div className="public-front-columns">
        <Projects
          load={load}
          path={source.projects}
          showVisibility={scope === "mine"}
          title={
            scope === "public"
              ? t("publicHome.projectsTitle")
              : t("home.projectsTitle")
          }
          onOpenProject={onOpenProject}
          onOpenBuild={onOpenBuild}
        />
        <LatestBuilds
          load={load}
          path={source.builds}
          onOpenProject={onOpenProject}
          onOpenBuild={onOpenBuild}
        />
      </div>
    </main>
  );
}
