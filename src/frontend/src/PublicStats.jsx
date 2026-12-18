/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

import React from "react";
import {
  FolderGit2,
  Hammer,
  CheckCircle2,
  XCircle,
  Loader,
  Percent,
  CalendarDays,
  Clock,
} from "lucide-react";
import {
  Card,
  CardHeader,
  CardTitle,
  CardDescription,
} from "./components/ui/card";
import { formatNumber } from "./i18n";

/** How long ago `value` was, in the largest whole unit: "42s", "7m", "3h", "12d". */
export function relativeTime(value, now = Date.now()) {
  if (!value) return "Never";
  const seconds = Math.max(
    0,
    Math.floor((now - new Date(value).getTime()) / 1000),
  );
  const units = [
    ["d", 86400],
    ["h", 3600],
    ["m", 60],
  ];
  for (const [unit, size] of units)
    if (seconds >= size)
      return `${formatNumber(Math.floor(seconds / size))}${unit}`;
  return `${formatNumber(seconds)}s`;
}

export function StatTile({ icon: Icon, label, value }) {
  return (
    <Card className="project-card stat-card">
      <CardHeader>
        <CardDescription className="stat-label">
          <Icon size={16} aria-hidden="true" />
          {label}
        </CardDescription>
        <CardTitle className="stat-value">{value}</CardTitle>
      </CardHeader>
    </Card>
  );
}

/** One figure in the statistics bar. */
function BarItem({ icon: Icon, label, value }) {
  return (
    <div className="stats-bar-item">
      <span className="stats-bar-label">
        <Icon size={14} aria-hidden="true" />
        {label}
      </span>
      <span className="stats-bar-value">{value}</span>
    </div>
  );
}

/**
 * Statistics for the public projects of the instance, shown as a bar at the top of the public front page.
 * Presentation only: `stats` is undefined while loading, `statsError` is set when loading failed.
 */
export default function PublicStats({
  stats,
  statsError,
  projectsLabel = "Public projects",
}) {
  const number = (n) => formatNumber(n);
  return (
    <section aria-labelledby="stats-heading">
      <h2 id="stats-heading" className="sr-only">
        Statistics
      </h2>
      {statsError ? (
        <div className="error-message" role="alert">
          {statsError}
        </div>
      ) : stats == null ? (
        <p className="loading-state" role="status">
          Loading statistics…
        </p>
      ) : (
        <Card className="project-card stats-bar grid gap-0 py-0">
          <BarItem
            icon={FolderGit2}
            label={projectsLabel}
            value={number(stats.projects)}
          />
          <BarItem icon={Hammer} label="Builds" value={number(stats.builds)} />
          <BarItem
            icon={CheckCircle2}
            label="Passed"
            value={number(stats.passed)}
          />
          <BarItem icon={XCircle} label="Failed" value={number(stats.failed)} />
          <BarItem
            icon={Loader}
            label="Running"
            value={number(stats.running)}
          />
          <BarItem
            icon={Percent}
            label="Success rate"
            value={
              stats.successRate == null
                ? "—"
                : `${Math.round(stats.successRate * 100)}%`
            }
          />
          <BarItem
            icon={CalendarDays}
            label="Last 7 days"
            value={number(stats.buildsLast7Days)}
          />
          <BarItem
            icon={Clock}
            label="Last build"
            value={relativeTime(stats.lastBuildAt)}
          />
        </Card>
      )}
    </section>
  );
}
