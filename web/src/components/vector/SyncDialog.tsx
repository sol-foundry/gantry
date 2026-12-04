import { useEffect, useState } from "react";
import { DownloadCloudIcon } from "lucide-react";
import { api } from "@/api";
import { ErrorAlert } from "@/components/common";
import { Button } from "@/components/ui/button";
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle, DialogTrigger } from "@/components/ui/dialog";
import { Field, FieldContent, FieldDescription, FieldLabel } from "@/components/ui/field";
import { Input } from "@/components/ui/input";
import { Spinner } from "@/components/ui/spinner";
import { Switch } from "@/components/ui/switch";
import type { VectorSyncJob } from "@/types";

const POLL_MS = 1500;

/** Fills this app's namespaces from another turbopuffer project; turbopuffer does the copying, so nothing passes through here. */
export function SyncDialog({ app, prefix, onFinished }: { app: string; prefix: string; onFinished: () => void }) {
  const [open, setOpen] = useState(false);
  const [region, setRegion] = useState("");
  const [key, setKey] = useState("");
  const [sourcePrefix, setSourcePrefix] = useState("");
  const [replace, setReplace] = useState(false);
  const [job, setJob] = useState<VectorSyncJob>();
  const [error, setError] = useState<string>();

  useEffect(() => {
    if (!job || job.state !== "running") return;
    const id = setInterval(() => {
      api
        .vectorSyncJob(app, job.id)
        .then((next) => {
          setJob(next);
          if (next.state !== "running") onFinished();
        })
        .catch((e: Error) => setError(e.message));
    }, POLL_MS);
    return () => clearInterval(id);
  }, [app, job, onFinished]);

  const start = async () => {
    setError(undefined);
    try {
      setJob(await api.vectorSync(app, { sourceRegion: region.trim(), sourceApiKey: key || undefined, sourcePrefix: sourcePrefix.trim(), namespaces: [], replace }));
      setKey("");
    } catch (e) {
      setError((e as Error).message);
    }
  };
  const running = job?.state === "running";

  return (
    <Dialog open={open} onOpenChange={setOpen}>
      <DialogTrigger render={<Button variant="outline" size="sm" />}>
        <DownloadCloudIcon />
        Sync from another project
      </DialogTrigger>
      <DialogContent>
        <DialogHeader>
          <DialogTitle>Sync from another turbopuffer project</DialogTitle>
          <DialogDescription>
            Copies namespaces, such as stage's, into this app's own (“{prefix}…”). turbopuffer copies them on its side, so the data never passes through your machine. Use a key that can only read.
          </DialogDescription>
        </DialogHeader>
        <div className="flex flex-col gap-4">
          <Field>
            <FieldLabel htmlFor="sync-region" className="text-xs">
              Source region
            </FieldLabel>
            <Input id="sync-region" value={region} placeholder="aws-us-east-1" spellCheck={false} onChange={(e) => setRegion(e.target.value)} />
          </Field>
          <Field>
            <FieldLabel htmlFor="sync-key" className="text-xs">
              Source API key
            </FieldLabel>
            <Input id="sync-key" type="password" value={key} placeholder="leave empty to use the saved one" autoComplete="off" onChange={(e) => setKey(e.target.value)} />
          </Field>
          <Field>
            <FieldLabel htmlFor="sync-prefix" className="text-xs">
              Source namespace prefix
            </FieldLabel>
            <Input id="sync-prefix" value={sourcePrefix} placeholder="stage-" spellCheck={false} onChange={(e) => setSourcePrefix(e.target.value)} />
            <FieldDescription className="text-xs">Namespaces that start with it are copied, with it replaced by “{prefix}”.</FieldDescription>
          </Field>
          <Field orientation="horizontal">
            <FieldContent>
              <FieldLabel htmlFor="sync-replace" className="text-xs">
                Replace what is already there
              </FieldLabel>
              <FieldDescription className="text-xs">A namespace of this app that has data is deleted first. Off, the sync stops without copying anything.</FieldDescription>
            </FieldContent>
            <Switch id="sync-replace" checked={replace} onCheckedChange={setReplace} />
          </Field>
          <ErrorAlert message={error ?? (job?.state === "failed" ? (job.message ?? "the sync failed") : undefined)} />
          {job && (
            <pre className="max-h-40 overflow-auto rounded-md border bg-muted/40 p-2 font-mono text-xs">
              {job.log.join("\n") || "starting…"}
              {job.state === "done" ? `\nCopied ${job.copied} namespace${job.copied === 1 ? "" : "s"}.` : ""}
            </pre>
          )}
        </div>
        <DialogFooter>
          <Button disabled={running || !region.trim() || !sourcePrefix.trim()} onClick={start}>
            {running ? <Spinner /> : null}
            {running ? "Copying…" : "Start sync"}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
