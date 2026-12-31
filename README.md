# cisys: Modern Continuous Integration System

[![Discussions](https://img.shields.io/github/discussions/mnemosyne-systems/cisys)](https://github.com/mnemosyne-systems/cisys/discussions) [![GitHub stars](https://img.shields.io/github/stars/mnemosyne-systems/cisys?style=social)](https://github.com/mnemosyne-systems/cisys/stargazers)

<p align="center">
  <img src="docs/logo/logo.svg" alt="cisys logo" width="256"/>
</p>

**cisys** is a modern continuous integration (CI) system for local installations and multi-user servers. It registers Git projects and runs Linux builds for them in disposable containers, started by hand, by new commits, by pull requests or on a schedule.

## Features

- Keycloak Single Sign-On (SSO) authentication with 3 roles (Member, Lead, Admin)
- Public and private projects, with direct project members and reusable teams
- Linux builds of a branch, started by hand, by new commits, by pull requests or on a schedule, run in a container with Docker or Podman
- Workflows in `.cisys/workflows/ci.yml`: jobs, steps, environment variables, dependencies, artifacts and build reports
- Build history with status, commit ID, timing, logs, comments, pinning, re-runs and cancellation
- Commit history per branch, and build status badges for public projects
- Private Git access through team tokens or environment-variable credential references
- Encrypted project secrets, and network access for build steps only to hosts an admin allows
- Project webhooks and email notifications
- Build queue, build retention, and limits for checkouts, artifacts and build resources
- Cross-project build reports and trends, with PDF export
- User and team management, and an audit log of administrative, project and build changes
- Articles, readable by everyone
- Branding (name, colors, logo and background image)
- Light and dark mode, and English and Arabic (right to left), chosen from the browser language
- Public front page for visitors who are not signed in: statistics, the public projects and their latest builds
- Home page for signed-in users: the same layout over their own projects, private ones included
- Administration home page with one tile per area for admins

## Documentation

- [Developer guide](docs/DEVELOPERS.md)
- [Build and run guide](docs/BUILDING.md)
- [Security notes](docs/SECURITY.md)
- [Entity diagram](docs/entity-diagram.md)
- [Roadmap](docs/ROADMAP.md)
- [Pull request guide](docs/PR_GUIDE.md)
- [Manual sources](docs/manual/en) (build with `docs/manual/en/generate-manual.sh`)
- [License](LICENSE)

Run `make` targets for the common tasks; see the Makefile section of the build guide.

## Technologies

**cisys** is built with

- [Quarkus](https://quarkus.io/) on [Java 25](https://openjdk.org/) for the backend
- [Keycloak](https://www.keycloak.org/) for identity management and Single Sign-On (SSO)
- [PostgreSQL](https://www.postgresql.org) for storage
- [JGit](https://www.eclipse.org/jgit/) for repository access
- [Docker](https://www.docker.com/) or [Podman](https://podman.io/) 5 or later for build containers
- [React](https://react.dev/) on the frontend, bundled with [Vite](https://vitejs.dev/)
- [shadcn/ui](https://ui.shadcn.com/) components with [Tailwind CSS](https://tailwindcss.com/)
- [Red Hat Text](https://github.com/RedHatOfficial/RedHatFont) as the default typeface
- [Maven](https://maven.apache.org/) for the backend build
- [Node.js and npm](https://nodejs.org/) for frontend dependencies

## Screenshots

### Public front page

![Public front page](docs/screenshots/front-page.png)

### Home — Member view

![Member home page](docs/screenshots/member-home.png)

### Administration — Admin view

![Administration home page](docs/screenshots/admin-home.png)

### Projects — Admin view

![Admin projects page](docs/screenshots/admin-projects.png)

### Project builds

![Project page with its builds](docs/screenshots/admin-builds.png)

## Getting started

Requires Java 25+, Maven, Node.js 24, npm, and Docker Compose or Podman with Compose. Images and dependencies must be downloadable. This setup is for a trusted local machine only.

Clone the repository:

```sh
git clone https://github.com/mnemosyne-systems/cisys.git
cd cisys
```

Start PostgreSQL and Keycloak:

```sh
make platform-start
```

Wait for Keycloak to become available at <http://localhost:9180>.

Run `make platform-stop` to stop the containers and keep their data, or `make reset` to stop them and delete their data after asking for confirmation.

Introducing the project team requires a database reset for databases created before this change: run `make reset`, which deletes the local PostgreSQL and Keycloak data volumes, including projects, builds and users. New projects automatically assign their creator the LEAD role at creation time; existing team data is not migrated or repaired. Databases created after the change are not affected, and not every future upgrade requires a reset.

Start the backend and the frontend in development mode:

```sh
make run
```

This installs the frontend dependencies when needed, runs the frontend in the background and the backend in the foreground. Stopping the backend also stops the frontend and signs all users out.

It does not compile or run the tests; use `make test` for those.

The application is available at <http://localhost:6173>.

The configuration is defined in `src/backend/main/resources/application.properties`.

### Ports

The local setup uses the following ports. The frontend, the backend API and Keycloak listen on all interfaces; the management interface and PostgreSQL are bound to the loopback interface. They are 1000 above the ports of [billetsys](https://github.com/mnemosyne-systems/billetsys), so both can run on the same machine; the management interface keeps `9000`, which billetsys does not use.

| Port   | Service             | Address                 | Started by                     |
| :----- | :------------------ | :---------------------- | :----------------------------- |
| `6173` | Frontend            | <http://localhost:6173> | `make run`                     |
| `6443` | Frontend over HTTPS | `https://<address>:6443` | `make run`                     |
| `9080` | Backend API         | <http://localhost:9080> | `make run`                     |
| `9000` | Management          | <http://localhost:9000> | `make run`                     |
| `9180` | Keycloak            | <http://localhost:9180> | `make platform-start`          |
| `6432` | PostgreSQL          | `localhost:6432`        | `make platform-start`          |
| `6005` | Java debugger       | `localhost:6005`        | `make run` (development mode)  |

Open the application on port `6173`.

### Signing in from another machine

Browsers only allow the Keycloak sign-in over HTTPS or on `localhost`. From another machine, open `https://<address>:6443` and accept the self-signed certificate; pages opened on port `6173` redirect there. The backend API and Keycloak's sign-in pages are served on the same address. The certificate is created with `openssl` on the first start, in `src/frontend/node_modules/.https`.

To use a host name instead of an IP address, add it to `src/frontend/.env`, separating several names with commas:

```sh
CISYS_ALLOWED_HOSTS=myhost
```

Keycloak imports `contrib/keycloak/realm.json` only into an empty data volume. A realm imported before this was added needs `/*` under **Valid redirect URIs** and `+` under **Valid post logout redirect URIs** on the `cisys-ui` client. Run `make platform-stop` and `make platform-start` once as well.

The development passwords are public, so only run this on a trusted network.

### Test accounts

The users defined for testing are

- Member: `member` / `member`. Lands on a home page with statistics, their own projects (public and private) and the latest builds in them. Can view public projects and the private projects they are assigned to, read build logs, and start, re-run and comment on builds in their projects. Cannot create projects, and edits only the projects where they hold a `LEAD` row.
- Lead: `lead` / `lead`. Everything a member can do, plus: create projects; manage any project they are a lead of (edit it, switch it between public and private, start, pin and cancel its builds, and manage its members); manage the teams they are a `LEAD` of; see the users in their projects under **Users**; and build cross-project **Reports**.
- Admin: `admin` / `admin`. Manages the instance. Lands on the **Administration** page with tiles for Projects, Images, Users, Audit, Queue, Builders, Reports, Settings, Articles and Manual. Can see and manage every project, user and team, create teams, delete projects, manage build images, builders, branding and settings, and read the audit log and build queue. Only admins see the **Manual** and the server version and commit in the footer.

The Keycloak admin console is at <http://localhost:9180/admin> with `admin` / `admin`.

### Windows

Install Docker Desktop with its WSL 2 backend and Ubuntu. Put the project in your Ubuntu home directory, install Java 25, Maven, Node.js 24 and npm inside Ubuntu, then follow the steps above from an Ubuntu terminal.

## Contributing

Contributions to **cisys** are managed on [GitHub.com](https://github.com/mnemosyne-systems/cisys/)

- [Ask a question](https://github.com/mnemosyne-systems/cisys/discussions)
- [Raise an issue](https://github.com/mnemosyne-systems/cisys/issues)
- [Feature request](https://github.com/mnemosyne-systems/cisys/issues)
- [Code submission](https://github.com/mnemosyne-systems/cisys/pulls)

Contributions are most welcome !

Please, consult our [Code of Conduct](CODE_OF_CONDUCT.md) policies for interacting in our community, and the [Contributing guide](CONTRIBUTING.md).

Consider giving the project a [star](https://github.com/mnemosyne-systems/cisys/stargazers) on [GitHub](https://github.com/mnemosyne-systems/cisys/) if you find it useful.

## License

[Eclipse Public License - v2.0](https://www.eclipse.org/legal/epl-2.0/)
