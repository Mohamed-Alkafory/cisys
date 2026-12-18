\newpage

# Introduction

[**cisys**](https://github.com/mnemosyne-systems/cisys) is a modern continuous integration (CI) system for local installations and multi-user servers. It registers Git projects and runs builds for them in disposable containers, started by hand, by new commits, by pull requests or on a schedule.

It provides sign-in through Keycloak, three roles, project registration with public and private visibility, Linux builds started by hand, by new commits, by pull requests or on a schedule, with stored logs, and configurable branding.

![Keycloak sign-in page](images/keycloak-login.png){ width=100% }

## Features

* Keycloak Single Sign-On (SSO) authentication with 3 roles (Member, Lead, Admin)
* Public and private projects, with direct project members and reusable teams
* Linux builds of a branch, started by hand, by new commits, by pull requests or on a schedule, run in a container with Docker or Podman
* Workflows in `.cisys/workflows/ci.yml`: jobs, steps, environment variables, dependencies, artifacts and build reports
* Build history with status, commit ID, timing, logs, comments, pinning, re-runs and cancellation
* Commit history per branch, and build status badges for public projects
* Private Git access through team tokens or environment-variable credential references
* Encrypted project secrets, and network access for build steps only to hosts an admin allows
* Project webhooks and email notifications
* Build queue, build retention, and limits for checkouts, artifacts and build resources
* Cross-project build reports and trends, with PDF export
* User and team management, and an audit log of administrative, project and build changes
* Articles, readable by everyone
* Branding (name, colors, logo and background image)
* Light and dark mode, and English and Arabic (right to left), chosen from the browser language
* Public front page for visitors who are not signed in: statistics, the public projects and their latest builds
* Home page for signed-in users: the same layout over their own projects, private ones included
* Administration home page with one tile per area for admins

## Roles

* **Members** can view public projects and the projects they belong to, and start, re-run and comment on builds there.
* **Leads** can additionally create projects, manage the projects they lead and use the build reports.
* **Admins** can see every project, change the branding, and use credential references for private Git.

## Project handling

Each project keeps

* A name and an HTTPS repository URL
* A private flag, which controls project and build-log visibility
* Its direct members, each a Keycloak subject with a `MEMBER` or `LEAD` role, and an optional team

## Build handling

Each build keeps

* The requester and the status (`QUEUED`, `RUNNING`, `PASSED`, `FAILED`, `CANCELLED`)
* The commit ID that was built
* Start and finish times
* The requested branch, the workflow file it ran, the image, the image digest and the container exit code
* The complete output, stored as a PostgreSQL large object
