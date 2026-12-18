\newpage

# Users

The **Users** page manages the people who use [**cisys**](https://github.com/mnemosyne-systems/cisys) and the projects they are assigned to. Leads open it with **Users** in the header, admins with the **Users** tile on the Administration page. A member who is a `LEAD` of a team sees **Teams** in the header instead, which opens only the Teams section. Users, passwords and roles are stored in Keycloak; cisys keeps only the projects each user is assigned to and their team memberships.

Team membership is managed separately on the **Teams** section under **Users**. Use that page to add, remove, or change team members and their roles.

## Admins

Admins see every user and can

* create a user with any role and a temporary password, then assign projects with **Edit user**
* change a user's email, names, role, projects and whether the account is enabled
* set a temporary password
* delete a user

Admins cannot remove their own admin role, disable themselves or delete themselves.

## Leads

A lead's projects are the projects where they are `LEAD`, directly or through the project's team. Leads see the users assigned to their projects and can

* create a member, assigned to at least one of their projects
* assign a member to, or remove a member from, their projects; searching also finds members of other projects
* set a temporary password for a member when every project the member can reach is one the lead leads

Leads cannot create leads or admins, change roles, names, email or the enabled flag, or delete users, and see only their own projects in each user's assignments.

## Members

Members have no access to the Users section. A member who is a team `LEAD` sees only the Teams section.

## Large organizations

The list is a table with the user name, name, email, role and projects of each user, 50 to a page. It can be searched by username, email or name and filtered by project; admins can also filter by role. A user can be assigned to several projects at once. Users added to a project from this page get the `MEMBER` role; make someone `LEAD` on the project's **Team** tab. A user name cannot be changed.

Deleting a user first removes their project and team memberships, so a user who is the last `LEAD` of a project or team cannot be deleted (`HTTP 409`).

## Temporary passwords

A new user, or one whose password was set from the Users page, must choose a new password when signing in next. Keycloak's password policy applies.

## Keycloak

The backend uses the `cisys-backend` service account, which needs the realm-management roles `manage-users`, `view-users` and `view-realm`. `contrib/keycloak/realm.json` grants them, but it is only imported into a new realm: grant them in the Keycloak admin console for an existing realm, or run `make reset`.
