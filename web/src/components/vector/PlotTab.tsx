import { useMemo, useState } from "react";
import { ScatterChartIcon } from "lucide-react";
import { api } from "@/api";
import { ErrorAlert } from "@/components/common";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Field, FieldLabel } from "@/components/ui/field";
import { Input } from "@/components/ui/input";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "@/components/ui/select";
import { Spinner } from "@/components/ui/spinner";
import { cellText } from "@/components/vector/RowsTable";
import { project, type Point2D } from "@/lib/projection";
import type { NamespaceInfo, VectorRow } from "@/types";

const SIZE = 560;
const PAD = 24;
const PALETTE = ["#4e79a7", "#f28e2b", "#e15759", "#76b7b2", "#59a14f", "#edc948", "#b07aa1", "#ff9da7", "#9c755f", "#bab0ac"];
const MAX_GROUPS = PALETTE.length - 1;
const NONE = "(none)";

interface Plotted {
  row: VectorRow;
  point: Point2D;
}

/** A 2D map of the first documents by id: close vectors land close together. How it is flattened is the service's projection option. */
export function PlotTab({ app, service, info }: { app: string; service: string; info: NamespaceInfo }) {
  const [count, setCount] = useState("500");
  const [plotted, setPlotted] = useState<Plotted[]>();
  const [progress, setProgress] = useState<number>();
  const [error, setError] = useState<string>();
  const [colorBy, setColorBy] = useState(NONE);
  const [hover, setHover] = useState<Plotted>();
  const [picked, setPicked] = useState<Plotted>();

  const draw = async () => {
    setError(undefined);
    setProgress(0);
    setPicked(undefined);
    try {
      const { rows } = await api.vectorSample(app, service, info.name, Math.min(2000, Math.max(3, Number(count) || 500)));
      const usable = rows.filter((row) => Array.isArray(row[info.vector!]));
      if (usable.length < 3) throw new Error("need at least 3 documents with a vector to plot");
      const points = await project(
        info.projection,
        usable.map((row) => row[info.vector!] as number[]),
        setProgress,
      );
      setPlotted(usable.map((row, i) => ({ row: { ...row, [info.vector!]: undefined }, point: points[i]! })));
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setProgress(undefined);
    }
  };

  const view = useMemo(() => {
    if (!plotted) return undefined;
    const xs = plotted.map((p) => p.point[0]);
    const ys = plotted.map((p) => p.point[1]);
    const [x0, x1, y0, y1] = [Math.min(...xs), Math.max(...xs), Math.min(...ys), Math.max(...ys)];
    const scale = (v: number, lo: number, hi: number) => PAD + ((v - lo) / (hi - lo || 1)) * (SIZE - 2 * PAD);
    return plotted.map((p) => ({ ...p, x: scale(p.point[0], x0, x1), y: SIZE - scale(p.point[1], y0, y1) }));
  }, [plotted]);

  // Colour by an attribute's value: the commonest few get their own colour, the rest share a grey.
  const colors = useMemo(() => {
    if (!plotted || colorBy === NONE) return undefined;
    const counts = new Map<string, number>();
    for (const { row } of plotted) counts.set(cellText(row[colorBy]), (counts.get(cellText(row[colorBy])) ?? 0) + 1);
    const top = [...counts.entries()].sort((a, b) => b[1] - a[1]).slice(0, MAX_GROUPS).map(([value]) => value);
    return new Map(top.map((value, i) => [value, PALETTE[i]!]));
  }, [plotted, colorBy]);
  const colorOf = (row: VectorRow) => (colors ? (colors.get(cellText(row[colorBy])) ?? "#9ca3af") : PALETTE[0]!);
  const colorable = info.attributes.filter((a) => !a.dims && a.name !== "id");

  if (!info.vector) return <p className="py-6 text-sm text-muted-foreground">This namespace has no vector attribute to plot.</p>;
  return (
    <div className="flex flex-col gap-4">
      <div className="flex flex-wrap items-end gap-4">
        <Field className="w-32">
          <FieldLabel htmlFor="plot-count" className="text-xs">
            Documents
          </FieldLabel>
          <Input id="plot-count" inputMode="numeric" value={count} onChange={(e) => setCount(e.target.value)} />
        </Field>
        <Field className="w-48">
          <FieldLabel htmlFor="plot-color" className="text-xs">
            Colour by
          </FieldLabel>
          <Select value={colorBy} onValueChange={(v) => v && setColorBy(v)}>
            <SelectTrigger id="plot-color" className="w-full font-mono text-xs">
              <SelectValue />
            </SelectTrigger>
            <SelectContent>
              <SelectItem value={NONE}>{NONE}</SelectItem>
              {colorable.map((a) => (
                <SelectItem key={a.name} value={a.name} className="font-mono text-xs">
                  {a.name}
                </SelectItem>
              ))}
            </SelectContent>
          </Select>
        </Field>
        <Button size="sm" disabled={progress !== undefined} onClick={draw}>
          {progress !== undefined ? <Spinner /> : <ScatterChartIcon />}
          {progress !== undefined && info.projection === "umap" ? `Projecting ${Math.round(progress * 100)}%` : "Plot"}
        </Button>
        <Badge variant="secondary" title="Set with the projection option of the service">
          {info.projection.toUpperCase()}
        </Badge>
      </div>
      <ErrorAlert message={error} />
      {view && (
        <div className="grid items-start gap-4 lg:grid-cols-[auto_minmax(0,1fr)]">
          <svg viewBox={`0 0 ${SIZE} ${SIZE}`} className="w-full max-w-[36rem] rounded-md border bg-card" role="img" aria-label="2D map of document vectors">
            {view.map((p, i) => (
              <circle
                key={i}
                cx={p.x}
                cy={p.y}
                r={picked === p || hover === p ? 6 : 3.5}
                fill={colorOf(p.row)}
                fillOpacity={0.8}
                stroke={picked === p ? "currentColor" : "none"}
                onMouseEnter={() => setHover(p)}
                onMouseLeave={() => setHover(undefined)}
                onClick={() => setPicked(p)}
                className="cursor-pointer"
              />
            ))}
          </svg>
          <div className="flex min-w-0 flex-col gap-3 text-xs">
            {colors && (
              <ul className="flex flex-wrap gap-x-3 gap-y-1">
                {[...colors.entries()].map(([value, color]) => (
                  <li key={value} className="flex items-center gap-1.5">
                    <span className="size-2.5 rounded-full" style={{ background: color }} />
                    <span className="font-mono">{value || "(empty)"}</span>
                  </li>
                ))}
              </ul>
            )}
            <Detail row={(hover ?? picked)?.row} />
          </div>
        </div>
      )}
    </div>
  );
}

function Detail({ row }: { row?: VectorRow }) {
  if (!row) return <p className="text-muted-foreground">Hover a point to see its document, click to keep it.</p>;
  return (
    <dl className="grid grid-cols-[auto_minmax(0,1fr)] gap-x-3 gap-y-1 font-mono">
      {Object.entries(row)
        .filter(([, value]) => value !== undefined)
        .map(([key, value]) => (
          <div key={key} className="contents">
            <dt className="text-muted-foreground">{key}</dt>
            <dd className="truncate" title={cellText(value)}>
              {cellText(value)}
            </dd>
          </div>
        ))}
    </dl>
  );
}
