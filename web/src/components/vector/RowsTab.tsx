import { useEffect, useState } from "react";
import { api } from "@/api";
import { ErrorAlert } from "@/components/common";
import { RowsTable } from "@/components/vector/RowsTable";
import { Button } from "@/components/ui/button";
import { Spinner } from "@/components/ui/spinner";
import type { VectorRow } from "@/types";

const PAGE = 50;

/** Documents in id order, fifty at a time; vectors are left out of the grid (see the Plot and Search tabs). */
export function RowsTab({ app, service, namespace }: { app: string; service: string; namespace: string }) {
  const [rows, setRows] = useState<VectorRow[]>([]);
  const [next, setNext] = useState<unknown>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string>();

  const load = (after?: unknown) => {
    setLoading(true);
    api
      .vectorRows(app, service, namespace, PAGE, after)
      .then((page) => {
        setRows((current) => (after === undefined ? page.rows : [...current, ...page.rows]));
        setNext(page.next ?? null);
        setError(undefined);
      })
      .catch((e: Error) => setError(e.message))
      .finally(() => setLoading(false));
  };
  // eslint-disable-next-line react-hooks/exhaustive-deps
  useEffect(() => load(), [app, service, namespace]);

  return (
    <div className="flex flex-col gap-3">
      <ErrorAlert message={error} />
      <RowsTable rows={rows} />
      <div className="flex items-center gap-3">
        {next !== null && (
          <Button variant="outline" size="sm" disabled={loading} onClick={() => load(next)}>
            {loading ? <Spinner /> : null}
            Load {PAGE} more
          </Button>
        )}
        <span className="text-xs text-muted-foreground">
          {loading && rows.length === 0 ? "Loading…" : `${rows.length} document${rows.length === 1 ? "" : "s"} shown`}
        </span>
      </div>
    </div>
  );
}
