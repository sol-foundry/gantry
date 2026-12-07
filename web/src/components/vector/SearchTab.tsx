import { useState } from "react";
import { SearchIcon } from "lucide-react";
import { api } from "@/api";
import { ErrorAlert } from "@/components/common";
import { RowsTable } from "@/components/vector/RowsTable";
import { Button } from "@/components/ui/button";
import { Field, FieldDescription, FieldLabel } from "@/components/ui/field";
import { Input } from "@/components/ui/input";
import { Spinner } from "@/components/ui/spinner";
import { Textarea } from "@/components/ui/textarea";
import type { NamespaceInfo, VectorRow, VectorSearch } from "@/types";

/** Nearest neighbours of a pasted vector, or BM25 matches for some text; optional turbopuffer filters narrow either. */
export function SearchTab({ app, service, info }: { app: string; service: string; info: NamespaceInfo }) {
  const canVector = !!info.vector;
  const canText = info.textAttributes.length > 0;
  const [mode, setMode] = useState<"vector" | "text">(canVector ? "vector" : "text");
  const [vector, setVector] = useState("");
  const [text, setText] = useState("");
  const [filters, setFilters] = useState("");
  const [limit, setLimit] = useState("10");
  const [rows, setRows] = useState<VectorRow[]>();
  const [error, setError] = useState<string>();
  const [busy, setBusy] = useState(false);

  const run = async () => {
    setError(undefined);
    const search: VectorSearch = { limit: Number(limit) || 10 };
    try {
      if (filters.trim()) search.filters = info.filterSyntax === "sql" ? filters.trim() : JSON.parse(filters);
      if (mode === "vector") {
        const parsed: unknown = JSON.parse(vector);
        if (!Array.isArray(parsed) || !parsed.every((n) => typeof n === "number")) throw new Error("the vector must be a JSON array of numbers");
        search.vector = parsed as number[];
      } else {
        search.text = text;
      }
    } catch (e) {
      setError(`${(e as Error).message}`);
      return;
    }
    setBusy(true);
    try {
      setRows((await api.vectorSearch(app, service, info.name, search)).rows);
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  };

  if (!canVector && !canText) {
    return <p className="py-6 text-sm text-muted-foreground">This namespace has no vector attribute and no attribute indexed for full-text search.</p>;
  }
  return (
    <div className="flex flex-col gap-4">
      <div className="flex gap-2">
        <Button size="sm" variant={mode === "vector" ? "default" : "outline"} disabled={!canVector} onClick={() => setMode("vector")}>
          Vector (ANN)
        </Button>
        <Button size="sm" variant={mode === "text" ? "default" : "outline"} disabled={!canText} onClick={() => setMode("text")}>
          Text ({info.textSearch})
        </Button>
      </div>
      {mode === "vector" ? (
        <Field>
          <FieldLabel htmlFor="vector-query" className="text-xs">
            Query vector{info.dims ? ` (${info.dims} numbers)` : ""}
          </FieldLabel>
          <Textarea id="vector-query" className="font-mono text-xs" rows={4} value={vector} placeholder="[0.12, -0.03, ...]" spellCheck={false} onChange={(e) => setVector(e.target.value)} />
          <FieldDescription className="text-xs">Paste an embedding from your own model; gantry doesn't embed text for you.</FieldDescription>
        </Field>
      ) : (
        <Field>
          <FieldLabel htmlFor="text-query" className="text-xs">
            Text (searched in {info.textAttributes.join(", ")})
          </FieldLabel>
          <Input id="text-query" value={text} onChange={(e) => setText(e.target.value)} />
        </Field>
      )}
      <div className="grid gap-4 sm:grid-cols-[1fr_8rem]">
        <Field>
          <FieldLabel htmlFor="vector-filters" className="text-xs">
            {info.filterSyntax === "sql" ? "Filter (optional, a SQL condition)" : "Filters (optional, turbopuffer syntax)"}
          </FieldLabel>
          <Input id="vector-filters" className="font-mono text-xs" value={filters} placeholder={info.filterSyntax === "sql" ? "category = 'shoes'" : '["category", "Eq", "shoes"]'} spellCheck={false} onChange={(e) => setFilters(e.target.value)} />
        </Field>
        <Field>
          <FieldLabel htmlFor="vector-limit" className="text-xs">
            Results
          </FieldLabel>
          <Input id="vector-limit" inputMode="numeric" value={limit} onChange={(e) => setLimit(e.target.value)} />
        </Field>
      </div>
      <div>
        <Button size="sm" disabled={busy} onClick={run}>
          {busy ? <Spinner /> : <SearchIcon />}
          Search
        </Button>
      </div>
      <ErrorAlert message={error} />
      {rows && <RowsTable rows={rows} />}
    </div>
  );
}
