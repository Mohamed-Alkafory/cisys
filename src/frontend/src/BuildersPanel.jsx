/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

import React, { useCallback, useEffect, useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import {
  Check,
  Copy,
  CopyCheck,
  Pause,
  Plus,
  ShieldOff,
  Trash2,
  X,
} from "lucide-react";
import { Button } from "./components/ui/button";
import { Badge } from "./components/ui/badge";
import { Input } from "./components/ui/input";
import { Label } from "./components/ui/label";
import { Card, CardContent, CardHeader, CardTitle } from "./components/ui/card";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "./components/ui/dialog";
import ConfirmDialog from "./components/layout/ConfirmDialog";
import PageHeader from "./components/layout/PageHeader";
import { formatDateTime, formatNumber } from "./i18n";

const REFRESH_MS = 5000;
const STATUSES = ["ONLINE", "OFFLINE", "PENDING", "DRAINING", "REVOKED"];
const LOCAL_BUILDER = {
  id: "local",
  name: "Local",
  status: "ONLINE",
  local: true,
};

function statusVariant(status) {
  if (status === "REVOKED") return "destructive";
  if (status === "DRAINING") return "outline";
  if (status === "ONLINE") return "secondary";
  return "outline";
}

const ACTIONS = {
  drain: { icon: Pause, method: "POST" },
  revoke: { icon: ShieldOff, method: "POST" },
  delete: { icon: Trash2, method: "DELETE" },
};

function actionIcon(action, size = 16) {
  const Icon = ACTIONS[action].icon;
  return <Icon size={size} aria-hidden="true" />;
}

export default function BuildersPanel({ api }) {
  const { t } = useTranslation();
  const [builders, setBuilders] = useState(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [working, setWorking] = useState("");
  const request = useRef(0);
  const [createOpen, setCreateOpen] = useState(false);
  const [name, setName] = useState("");
  const [slots, setSlots] = useState("1");
  const [creating, setCreating] = useState(false);
  const [formError, setFormError] = useState("");
  const [created, setCreated] = useState(null);
  const [copied, setCopied] = useState(false);
  const [confirm, setConfirm] = useState(null);

  const load = useCallback(async () => {
    const id = ++request.current;
    try {
      const list = await api("/builders");
      if (id !== request.current) return;
      setBuilders(Array.isArray(list) ? list : []);
      setError("");
    } catch (e) {
      if (id === request.current)
        setError(e.message || t("builders.loadError"));
    } finally {
      if (id === request.current) setLoading(false);
    }
  }, [api, t]);

  useEffect(() => {
    void load();
    const timer = setInterval(() => void load(), REFRESH_MS);
    return () => clearInterval(timer);
  }, [load]);

  function openCreate() {
    setName("");
    setSlots("1");
    setFormError("");
    setCreated(null);
    setCopied(false);
    setCreateOpen(true);
  }

  function closeCreate() {
    if (creating) return;
    setCreateOpen(false);
    setCreated(null);
    setCopied(false);
    setFormError("");
  }

  async function create(event) {
    event.preventDefault();
    const trimmed = name.trim();
    if (!trimmed) {
      setFormError(t("builders.create.nameRequired"));
      return;
    }
    const wanted = Number(slots);
    if (!Number.isInteger(wanted) || wanted < 1 || wanted > 256) {
      setFormError(t("builders.create.slotsRange"));
      return;
    }
    setCreating(true);
    setFormError("");
    try {
      const made = await api("/builders", {
        method: "POST",
        body: JSON.stringify({ name: trimmed, slots: wanted }),
      });
      setCreated(made);
      setNotice(t("builders.create.created", { name: made.name }));
      void load();
    } catch (e) {
      setFormError(e.message || t("builders.create.failed"));
    } finally {
      setCreating(false);
    }
  }

  async function copyToken() {
    try {
      await navigator.clipboard.writeText(created.enrollmentToken);
      setCopied(true);
      window.setTimeout(() => setCopied(false), 1500);
    } catch {
      setFormError(t("builders.enroll.copyFailed"));
    }
  }

  async function runAction() {
    if (!confirm) return;
    const { builder, action } = confirm;
    const spec = ACTIONS[action];
    setConfirm(null);
    setWorking(`${action}:${builder.id}`);
    setError("");
    setNotice("");
    try {
      await api(
        `/builders/${builder.id}${action === "delete" ? "" : `/${action}`}`,
        {
          method: spec.method,
        },
      );
      setNotice(t(`builders.notices.${action}`, { name: builder.name }));
      await load();
    } catch (e) {
      setError(
        e.message ||
          t("builders.actionFailed", {
            action: t(`builders.actions.${action}.verb`),
          }),
      );
    } finally {
      setWorking("");
    }
  }

  const allBuilders =
    builders == null ? [LOCAL_BUILDER] : [LOCAL_BUILDER, ...builders];
  const counts = Object.fromEntries(STATUSES.map((status) => [status, 0]));
  for (const builder of allBuilders) {
    if (counts[builder.status] != null) counts[builder.status] += 1;
  }

  return (
    <main id="builders" className="page-container">
      <PageHeader
        title={t("builders.title")}
        className="mb-4"
        actions={
          <Button
            type="button"
            size="icon"
            onClick={openCreate}
            title={t("builders.add")}
            aria-label={t("builders.add")}
          >
            <Plus size={16} aria-hidden="true" />
          </Button>
        }
      />
      {!loading && (
        <p className="build-meta mb-4">
          {t("builders.summary", {
            online: formatNumber(counts.ONLINE),
            offline: formatNumber(counts.OFFLINE),
            pending: formatNumber(counts.PENDING),
            draining: formatNumber(counts.DRAINING),
            revoked: formatNumber(counts.REVOKED),
          })}
        </p>
      )}
      {error && (
        <div className="error-message" role="alert">
          {error}
        </div>
      )}
      {notice && (
        <div className="success-message" role="status">
          {notice}
        </div>
      )}
      <Card className="project-card">
        <CardHeader>
          <CardTitle>{t("builders.title")}</CardTitle>
        </CardHeader>
        <CardContent>
          {loading ? (
            <p className="loading-state" role="status">
              {t("builders.loading")}
            </p>
          ) : (
            allBuilders.map((builder) => {
              const running = builder.runningBuilds ?? 0;
              return (
                <div className="user-row" key={builder.id}>
                  <div className="project-name">
                    <strong>
                      {builder.local ? t("builders.local") : builder.name}
                    </strong>{" "}
                    <Badge variant={statusVariant(builder.status)}>
                      {builder.status}
                    </Badge>
                  </div>
                  {builder.local ? (
                    <p className="project-url">
                      {t("builders.localDescription")}
                    </p>
                  ) : (
                    <>
                      <p className="project-url">
                        <span>
                          {t("builders.usage", {
                            running: formatNumber(running),
                            slots: formatNumber(builder.slots),
                          })}
                        </span>
                        {" · "}
                        {[
                          builder.version
                            ? t("builders.agentVersion", {
                                version: builder.version,
                              })
                            : t("builders.versionUnknown"),
                          builder.lastSeenAt
                            ? t("builders.lastSeen", {
                                time: formatDateTime(builder.lastSeenAt),
                              })
                            : t("builders.neverSeen"),
                        ]
                          .filter(Boolean)
                          .join(" · ")}
                      </p>
                      <div className="queue-actions">
                        <Button
                          type="button"
                          size="icon-sm"
                          variant="outline"
                          title={t("builders.actions.drain.label")}
                          disabled={
                            Boolean(working) ||
                            builder.status === "DRAINING" ||
                            builder.status === "REVOKED"
                          }
                          aria-label={t("builders.named.drain", {
                            name: builder.name,
                          })}
                          onClick={() =>
                            setConfirm({ builder, action: "drain" })
                          }
                        >
                          {actionIcon("drain")}
                        </Button>
                        <Button
                          type="button"
                          size="icon-sm"
                          variant="outline"
                          title={t("builders.actions.revoke.label")}
                          disabled={
                            Boolean(working) || builder.status === "REVOKED"
                          }
                          aria-label={t("builders.named.revoke", {
                            name: builder.name,
                          })}
                          onClick={() =>
                            setConfirm({ builder, action: "revoke" })
                          }
                        >
                          {actionIcon("revoke")}
                        </Button>
                        <Button
                          type="button"
                          size="icon-sm"
                          variant="outline"
                          title={
                            running > 0
                              ? t("builders.deleteRunning")
                              : t("builders.actions.delete.label")
                          }
                          disabled={Boolean(working) || running > 0}
                          aria-label={t("builders.named.delete", {
                            name: builder.name,
                          })}
                          onClick={() =>
                            setConfirm({ builder, action: "delete" })
                          }
                        >
                          {actionIcon("delete")}
                        </Button>
                      </div>
                    </>
                  )}
                </div>
              );
            })
          )}
        </CardContent>
      </Card>

      <Dialog open={createOpen} onOpenChange={(open) => !open && closeCreate()}>
        <DialogContent showCloseButton={false}>
          {created ? (
            <>
              <DialogHeader>
                <DialogTitle>
                  {t("builders.enroll.title", { name: created.name })}
                </DialogTitle>
                <DialogDescription>
                  {t("builders.enroll.description")}
                </DialogDescription>
              </DialogHeader>
              <div className="form-field">
                <Label htmlFor="builder-enrollment-token">
                  {t("builders.enroll.token")}
                </Label>
                <Input
                  id="builder-enrollment-token"
                  readOnly
                  value={created.enrollmentToken}
                />
                {formError && (
                  <div className="error-message" role="alert">
                    {formError}
                  </div>
                )}
                <p className="build-meta">{t("builders.enroll.hint")}</p>
                <code className="build-meta">
                  {`curl -fsS -X POST "$CISYS_SERVER/api/builder/enroll" -H 'Content-Type: application/json' --data '{"token":"<token>"}'`}
                </code>
              </div>
              <DialogFooter className="flex-row justify-end">
                <Button
                  type="button"
                  size="icon"
                  variant="outline"
                  onClick={copyToken}
                  title={
                    copied
                      ? t("builders.enroll.copied")
                      : t("builders.enroll.copy")
                  }
                  aria-label={
                    copied
                      ? t("builders.enroll.copied")
                      : t("builders.enroll.copy")
                  }
                >
                  {copied ? (
                    <CopyCheck size={16} aria-hidden="true" />
                  ) : (
                    <Copy size={16} aria-hidden="true" />
                  )}
                </Button>
                <Button
                  type="button"
                  size="icon"
                  onClick={closeCreate}
                  title={t("builders.enroll.done")}
                  aria-label={t("builders.enroll.done")}
                >
                  <Check size={16} aria-hidden="true" />
                </Button>
              </DialogFooter>
            </>
          ) : (
            <form onSubmit={create} className="grid gap-4">
              <DialogHeader>
                <DialogTitle>{t("builders.addDialog.title")}</DialogTitle>
              </DialogHeader>
              <div className="form-field">
                <Label htmlFor="builder-name">
                  {t("builders.create.name")}
                </Label>
                <Input
                  id="builder-name"
                  autoFocus
                  required
                  maxLength="100"
                  value={name}
                  onChange={(e) => setName(e.target.value)}
                  placeholder={t("builders.create.namePlaceholder")}
                />
              </div>
              <div className="form-field">
                <Label htmlFor="builder-slots">
                  {t("builders.create.slots")}
                </Label>
                <Input
                  id="builder-slots"
                  type="number"
                  min="1"
                  max="256"
                  required
                  value={slots}
                  onChange={(e) => setSlots(e.target.value)}
                />
              </div>
              {formError && (
                <div className="error-message" role="alert">
                  {formError}
                </div>
              )}
              <DialogFooter className="flex-row justify-end">
                <Button
                  type="button"
                  size="icon"
                  variant="outline"
                  onClick={closeCreate}
                  disabled={creating}
                  title={t("builders.addDialog.cancel")}
                  aria-label={t("builders.addDialog.cancel")}
                >
                  <X size={16} aria-hidden="true" />
                </Button>
                <Button
                  type="submit"
                  size="icon"
                  disabled={creating}
                  title={t("builders.addDialog.submit")}
                  aria-label={t("builders.addDialog.submit")}
                >
                  <Plus size={16} aria-hidden="true" />
                </Button>
              </DialogFooter>
            </form>
          )}
        </DialogContent>
      </Dialog>

      <ConfirmDialog
        open={confirm != null}
        title={confirm ? t(`builders.actions.${confirm.action}.title`) : ""}
        message={confirm ? t(`builders.actions.${confirm.action}.message`) : ""}
        confirmLabel={
          confirm ? t(`builders.actions.${confirm.action}.label`) : undefined
        }
        confirmIcon={confirm ? actionIcon(confirm.action) : undefined}
        onConfirm={() => void runAction()}
        onCancel={() => setConfirm(null)}
      />
    </main>
  );
}
