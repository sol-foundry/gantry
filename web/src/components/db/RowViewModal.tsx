import { Fragment, type ReactNode } from "react";
import { KeyRoundIcon } from "lucide-react";
import { CopyButton } from "@/components/common";
import { Button } from "@/components/ui/button";
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from "@/components/ui/dialog";
import { ScrollArea } from "@/components/ui/scroll-area";
import type { TableDetail } from "@/types";

/** A row to read: its values by column, in the grid's column order, and the columns whose values the server cut. */
export interface RowView {
  values: [string, string | null][];
  clipped: Set<string>;
}

const JSON_TOKEN = /"(?:[^"\\]|\\.)*"|-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?|true|false|null|[{}[\],:]|\s+/y;

/** The tokens of a JSON object or array, whitespace dropped; undefined for anything else, which is shown as stored. */
function jsonTokens(value: string): string[] | undefined {
  const trimmed = value.trimStart();
  if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return undefined;
  try {
    JSON.parse(value);
  } catch {
    return undefined;
  }
  const tokens: string[] = [];
  JSON_TOKEN.lastIndex = 0;
  while (JSON_TOKEN.lastIndex < value.length) {
    const match = JSON_TOKEN.exec(value);
    if (!match) return undefined;
    if (match[0].trim()) tokens.push(match[0]);
  }
  return tokens;
}

const CLOSER: Record<string, string> = { "{": "}", "[": "]" };

/**
 * JSON indented and colored by kind. Built from the stored text rather than re-serialized, so numbers keep their exact
 * digits (big ids, trailing zeros) that a parse would round or drop.
 */
function JsonValue({ tokens }: { tokens: string[] }) {
  const out: ReactNode[] = [];
  let depth = 0;
  const newline = () => "\n" + "  ".repeat(depth);
  const punct = (text: string) => <span className="text-muted-foreground">{text}</span>;
  for (let i = 0; i < tokens.length; i++) {
    const token = tokens[i];
    let node: ReactNode;
    if (token in CLOSER) {
      if (tokens[i + 1] === CLOSER[token]) {
        node = punct(token + tokens[++i]);
      } else {
        depth++;
        node = (
          <>
            {punct(token)}
            {newline()}
          </>
        );
      }
    } else if (token === "}" || token === "]") {
      depth--;
      node = (
        <>
          {newline()}
          {punct(token)}
        </>
      );
    } else if (token === ",") {
      node = (
        <>
          {punct(",")}
          {newline()}
        </>
      );
    } else if (token === ":") {
      node = punct(": ");
    } else if (token.startsWith('"')) {
      // A string followed by a colon is a key.
      const tone = tokens[i + 1] === ":" ? "text-sky-700 dark:text-sky-400" : "text-emerald-700 dark:text-emerald-400";
      node = <span className={tone}>{token}</span>;
    } else if (token === "null") {
      node = <span className="text-muted-foreground italic">null</span>;
    } else if (token === "true" || token === "false") {
      node = <span className="text-violet-700 dark:text-violet-400">{token}</span>;
    } else {
      node = <span className="text-amber-700 dark:text-amber-400">{token}</span>;
    }
    out.push(<Fragment key={i}>{node}</Fragment>);
  }
  return out;
}

function Value({ value }: { value: string | null }) {
  if (value === null) return <span className="text-muted-foreground italic">NULL</span>;
  const tokens = jsonTokens(value);
  return tokens ? <JsonValue tokens={tokens} /> : value;
}

/** One row, read-only: each column's name beside its full value, wrapped rather than truncated. */
export function RowViewModal({ table, row, onClose }: { table: TableDetail; row: RowView; onClose: () => void }) {
  const types = new Map(table.columns.map((column) => [column.name, column]));
  return (
    <Dialog open onOpenChange={(open) => !open && onClose()}>
      <DialogContent className="flex max-h-[90vh] flex-col overflow-hidden sm:max-w-5xl">
        <DialogHeader>
          <DialogTitle>Row in {table.name}</DialogTitle>
          <DialogDescription>{row.values.length} columns</DialogDescription>
        </DialogHeader>
        <ScrollArea className="-mx-4 min-h-0 flex-1" contentClassName="px-4">
          <dl className="grid grid-cols-[minmax(0,14rem)_minmax(0,1fr)] gap-x-4 text-sm">
            {row.values.map(([name, value]) => {
              const column = types.get(name);
              return (
                <div key={name} className="col-span-2 grid grid-cols-subgrid border-b py-2 last:border-b-0">
                  <dt className="min-w-0">
                    <div className="flex items-center gap-1 font-mono text-xs font-medium break-all">
                      {name}
                      {column?.primaryKey && <KeyRoundIcon className="size-3 shrink-0 text-amber-500" />}
                    </div>
                    {column && <div className="font-mono text-[11px] text-muted-foreground">{column.type}</div>}
                  </dt>
                  <dd className="min-w-0">
                    {row.clipped.has(name) && (
                      <span className="mr-1 rounded bg-amber-500/15 px-1 text-[10px] text-amber-700 dark:text-amber-400">64 KB+</span>
                    )}
                    <pre className="inline font-mono text-xs whitespace-pre-wrap break-all">
                      <Value value={value} />
                    </pre>
                  </dd>
                </div>
              );
            })}
          </dl>
        </ScrollArea>
        <DialogFooter>
          <CopyButton text={JSON.stringify(Object.fromEntries(row.values), null, 2)} label="Copy as JSON" />
          <Button variant="outline" onClick={onClose}>
            Close
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
