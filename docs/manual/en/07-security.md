\newpage

# Security

The **Security** model in cisys controls who can sign in, what they can access, and which actions each role may perform.

## Keycloak

Cisys uses **Keycloak** as its identity provider.

* **Centralized credentials**: passwords and accounts are managed in Keycloak, not in cisys.
* **Role-based access control**: the realm roles `member`, `lead` and `admin` decide which actions are available.
* **PKCE**: the browser uses the authorization-code flow with PKCE as the public client `cisys-ui`.

The backend validates the access token, reads roles from `realm_access/roles` and uses the immutable subject (`sub`) as the user identity.

## How to sign in

1. Open the application at <http://localhost:6173>.
2. If you are not signed in, click **Sign in** in the header.
3. Enter your user name and password and click **Sign In**.

![Keycloak sign-in page](images/keycloak-login.png){ width=100% }

4. Keycloak redirects you back to cisys.

To sign out, select **Sign out** in the account menu (the user icon) in the header. You return to the public front page.

## Public front page

![Public front page](images/front-page.png){ width=100% }

Visitors who are not signed in see the public front page. A bar at the top shows statistics for the public projects of the instance:

* The number of public projects
* Their builds, and how many passed, failed or are running
* The success rate of finished builds
* The number of builds started in the last 7 days
* How long ago the last build was, in seconds (`s`), minutes (`m`), hours (`h`) or days (`d`)

Below the bar, the public projects are listed on the left, each with its newest build, and the newest builds of those projects on the right, newest first. The builds are shown ten to a page, with buttons for the previous and next page when there are more.

Private projects and their builds are never shown or counted, and the page does not show who requested a build.

## Home page

When you are signed in, `/` is your home page; click the logo in the header to return to it. The projects list is at `/projects`.

![Administration, Admin view](images/home-admin.png){ width=100% }

![Home page, Member view](images/home-member.png){ width=100% }

* Administrators see **Administration**: one tile for each area (Projects, Images, Users, Audit, Queue, Builders, Reports, Settings, Articles and Manual), each except Settings with a figure for it, such as the number of projects or the builds running and queued. The header has no page links for administrators; the tiles replace them.
* Other users see the same layout as the public front page, over the projects they own or are a member of, directly or through a team, private projects included: the statistics bar, their projects on the left, each with an open (public) or closed (private) lock icon, and the newest builds of those projects on the right, ten to a page.

Only administrators see the **Manual** icon in the header. Administrators also see the version and commit of the server in the footer.

## Development accounts

* Member: `member` / `member`. Lands on a home page with statistics, their own projects (public and private) and the latest builds in them. Can view public projects and the private projects they are assigned to, read build logs, and start, re-run and comment on builds in their projects. Cannot create projects, and edits only the projects where they hold a `LEAD` row.
* Lead: `lead` / `lead`. Everything a member can do, plus: create projects; manage any project they are a lead of (edit it, switch it between public and private, start, pin and cancel its builds, and manage its members); manage the teams they are a `LEAD` of; create members and assign them to their projects, and set their temporary passwords, under **Users**; and build cross-project **Reports**.
* Admin: `admin` / `admin`. Manages the instance. Lands on the **Administration** page with tiles for Projects, Images, Users, Audit, Queue, Builders, Reports, Settings, Articles and Manual. Can see and manage every project, user and team, create teams, delete projects, manage build images, builders, branding and settings, and read the audit log and build queue. Only admins see the **Manual** and the server version and commit in the footer.

These credentials, HTTP, and Keycloak development mode are for a trusted local machine only and must be replaced for any shared server. A production build refuses to start while `DB_PASSWORD` or `KEYCLOAK_ADMIN_CLIENT_SECRET` is blank or still the development value, or while proxy forwarding is on without `TRUSTED_PROXIES`.

Anonymous requests (the front page, public project pages, their logs and the public statistics) are rate limited per client: 120 requests per 60 seconds by default (`cisys.public.rate-limit.requests`, `cisys.public.rate-limit.window-seconds`, `cisys.public.rate-limit.max-clients`; `0` requests turns it off). A client over the limit gets `429` with `Retry-After`. Behind a reverse proxy, configure proxy forwarding, or every visitor shares one limit.

With `cisys.session.invalidate-on-shutdown` (`SESSION_INVALIDATE_ON_SHUTDOWN`, default `false`) cisys signs every user out of the realm when it stops.

## Authorization

Private projects and their build logs are visible to direct project members, members of the project's
team, and admins. The effective project role is the higher of the direct project role and the team
role. Any user with effective project access can start a build; effective project LEADs can manage
the project. Only admins set the project `credentialRef`; team LEADs and admins set or clear the
team's encrypted repository token.
The full endpoint mapping is in `docs/SECURITY.md`.

## Master key

Team repository tokens, webhook signing secrets and project build secrets are stored encrypted. The key is derived from a master key file, `~/.cisys/master.key`, which cisys never creates itself. Create it once as the user that runs cisys, not as root:

```sh
contrib/cisys-admin master-key -g
```

* `-g` generates a random 64-character key. Without it the key is read from `CISYS_MASTER_KEY`, or you are prompted. A key must have at least 8 characters and at most 8191 bytes.
* The directory is created with mode `0700` and the file with `0600`. cisys refuses the file if it or its directory is accessible to group or others.
* An existing file is never replaced. Set `CISYS_MASTER_KEY_FILE` to use another path, for both the command and the server.
* The file holds the key and a random salt in base64. cisys derives the AES-256 key with PBKDF2-HMAC-SHA256 and 600,000 iterations the first time it is needed and keeps it in memory.

cisys starts without the file, but team tokens and project secrets cannot be saved (`503`) and webhooks cannot be added or rotated (`400`) until it exists; a new file is picked up without a restart, while a replaced file takes effect after a restart. Back the file up and keep it private. If it is lost or replaced, re-enter the team tokens and project secrets, and rotate the webhook secrets. When upgrading from `CISYS_SECRET_KEY`, create the file and keep `CISYS_SECRET_KEY` set until cisys has restarted once: it re-encrypts the stored tokens and webhook secrets with the master key at startup, and webhook secrets do not change.

## Audit log

Administrative, ownership, security-sensitive and privileged build actions are recorded with their actor and target. Only admins can read the **Audit** page and the `/api/audit` API. Password resets are recorded, but passwords, tokens, secrets, request bodies, build logs and image data never are. See the **Audit log** chapter for the event catalog, outcomes, retention and the limits of the audit guarantee.

## Monitoring

The backend answers four monitoring endpoints without a token on the management interface, a separate HTTP server on port `9000`, so a probe or a Prometheus agent can use them:

* <http://localhost:9000/health> — all health checks
* <http://localhost:9000/health/live> — the application is running
* <http://localhost:9000/health/ready> — the application can serve requests, including the database check
* <http://localhost:9000/metrics> — metrics in the Prometheus exposition format

They are separate from the API, which keeps its own authentication. The management interface has no authentication by default, so an `Authorization` header is ignored. In a production build it binds to `0.0.0.0`, so do not expose port `9000` to untrusted networks; keep it on an internal network or behind a firewall. Set `quarkus.management.host` or `QUARKUS_MANAGEMENT_HOST` to change the address.

## Build runner

Builds execute repository-controlled code through the local container engine. Read the **Builds** chapter, including the trust boundary, before enabling the runner.

## TLS

TLS is not configured. Terminate TLS in a reverse proxy or configure the Quarkus TLS registry before any shared deployment.
