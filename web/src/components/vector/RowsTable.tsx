import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from "@/components/ui/table";
import type { VectorRow } from "@/types";

const CELL_LIMIT = 120;

/** One cell as text: strings as they are, everything else as compact JSON, cut at a readable length. */
export function cellText(value: unknown): string {
  if (value === null || value === undefined) return "";
  const text = typeof value === "string" ? value : JSON.stringify(value);
  return text.length > CELL_LIMIT ? `${text.slice(0, CELL_LIMIT)}…` : text;
}

/** Columns in the order the documents show them: `id` first, the search score next, then the rest as found. */
export function columnsOf(rows: VectorRow[]): string[] {
  const seen = new Set<string>();
  for (const row of rows) for (const key of Object.keys(row)) seen.add(key);
  const rest = [...seen].filter((key) => key !== "id" && key !== "$dist");
  return [...(seen.has("id") ? ["id"] : []), ...(seen.has("$dist") ? ["$dist"] : []), ...rest];
}

export function RowsTable({ rows, onSelect }: { rows: VectorRow[]; onSelect?: (row: VectorRow) => void }) {
  const columns = columnsOf(rows);
  if (rows.length === 0) return <p className="py-6 text-center text-sm text-muted-foreground">No documents.</p>;
  return (
    <div className="max-h-[32rem] overflow-auto rounded-md border">
      <Table>
        <TableHeader>
          <TableRow>
            {columns.map((column) => (
              <TableHead key={column} className="font-mono text-xs">
                {column}
              </TableHead>
            ))}
          </TableRow>
        </TableHeader>
        <TableBody>
          {rows.map((row, index) => (
            <TableRow key={`${String(row.id)}-${index}`} onClick={onSelect ? () => onSelect(row) : undefined} className={onSelect ? "cursor-pointer" : undefined}>
              {columns.map((column) => (
                <TableCell key={column} className="max-w-72 truncate font-mono text-xs" title={cellText(row[column])}>
                  {column === "$dist" && typeof row[column] === "number" ? (row[column] as number).toFixed(4) : cellText(row[column])}
                </TableCell>
              ))}
            </TableRow>
          ))}
        </TableBody>
      </Table>
    </div>
  );
}
