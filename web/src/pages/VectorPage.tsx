import { type ReactNode, useEffect, useRef, useState } from "react";
import { DatabaseIcon, DownloadCloudIcon, ListIcon, RefreshCwIcon, ScatterChartIcon, SearchIcon, Table2Icon, TableIcon, Trash2Icon } from "lucide-react";
import { toast } from "sonner";
import { api } from "@/api";
import { ConfirmButton, ErrorAlert, IconStrip, STRIP_BUTTON, StripButton } from "@/components/common";
import { ACTIVE } from "@/components/db/TablesAside";
import { PlotTab } from "@/components/vector/PlotTab";
import { RowsTab } from "@/components/vector/RowsTab";
import { SearchTab } from "@/components/vector/SearchTab";
import { SyncDialog } from "@/components/vector/SyncDialog";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Empty, EmptyDescription, EmptyHeader, EmptyMedia, EmptyTitle } from "@/components/ui/empty";
import { InputGroup, InputGroupAddon, InputGroupInput } from "@/components/ui/input-group";
import { ScrollArea } from "@/components/ui/scroll-area";
import { Separator } from "@/components/ui/separator";
import { Skeleton } from "@/components/ui/skeleton";
import { Tabs, TabsContent, TabsList, TabsTrigger } from "@/components/ui/tabs";
import { Tooltip, TooltipContent, TooltipTrigger } from "@/components/ui/tooltip";
import { useLoad } from "@/hooks";
import { HeaderSlot } from "@/lib/header";
import { href, navigate } from "@/lib/router";
import { ServiceIcon, serviceLabel } from "@/lib/services";
import { cn } from "@/lib/utils";
import type { NamespaceInfo, NamespaceSummary } from "@/types";

function size(bytes?: number | null): string {
  if (bytes === null || bytes === undefined) return "";
  if (bytes < 1024) return `${bytes} B`;
  const units = ["KB", "MB", "GB", "TB"];
  let value = bytes / 1024;
  let unit = 0;
  while (value >= 1024 && unit < units.length - 1) (value /= 1024), unit++;
  return `${value.toFixed(value < 10 ? 1 : 0)} ${units[unit]}`;
}

const UNITS: Record<string, { one: string; many: string; none: string }> = {
  turbopuffer: { one: "namespace", many: "Namespaces", none: "No namespaces yet. Your app creates one with its first write." },
  pgvector: { one: "table", many: "Tables", none: "No table has a vector column yet. Create one with a migration: embedding vector(1536)." },
};

/** A tab panel that fills the area under the top bar and scrolls on its own. */
const PANEL = "flex min-h-0 flex-col";

/** Explorer of one vector service (turbopuffer or pgvector): its namespaces or tables, their documents, search and a 2D plot. */
export function VectorPage({ app, service, namespace }: { app: string; service: string; namespace?: string }) {
  const namespaces = useLoad(() => api.vectorNamespaces(app, service), [app, service]);
  const [syncing, setSyncing] = useState(false);
  const [refreshKey, setRefreshKey] = useState(0);
  const units = UNITS[service]!;
  const data = namespaces.data;
  const select = (name: string | undefined, replace = false) => navigate(name ? href.table(app, service as "turbopuffer", [name]) : href.tool(app, service as "turbopuffer"), { replace });
  const refresh = () => {
    namespaces.reload();
    setRefreshKey((k) => k + 1);
  };

  return (
    <>
      <HeaderSlot slot="crumb">
        <ServiceIcon id={service} className="size-4 shrink-0" />
        <span className="truncate">{serviceLabel(service)}</span>
        {data?.prefix && <span className="shrink-0 text-muted-foreground">({data.prefix}…)</span>}
      </HeaderSlot>
      {service === "turbopuffer" && data && <SyncDialog app={app} prefix={data.prefix} open={syncing} onOpenChange={setSyncing} onFinished={refresh} />}
      {/* Full bleed, as on the database page: each pane scrolls itself under the top bar. */}
      <div className="-m-4 flex h-[calc(100svh-2.75rem)] min-h-0 flex-col md:-m-6 md:h-[calc(100svh-3.75rem)]">
        {namespaces.error && (
          <div className="flex shrink-0 flex-col gap-4 border-b p-4">
            <ErrorAlert message={namespaces.error} title={`Could not reach ${serviceLabel(service)}`} />
          </div>
        )}
        <Tabs defaultValue="rows" className="min-h-0 flex-1 gap-0 data-horizontal:flex-row">
          <HeaderSlot slot="actions">
            <IconStrip>
              <TabsList className="h-full bg-transparent p-0">
                <TabIcon value="rows" label="Documents" icon={<TableIcon />} />
                <TabIcon value="search" label="Search" icon={<SearchIcon />} />
                <TabIcon value="plot" label="Plot" icon={<ScatterChartIcon />} />
                <TabIcon value="schema" label="Schema" icon={<ListIcon />} />
              </TabsList>
              {service === "turbopuffer" && (
                <>
                  <Separator orientation="vertical" className="mx-0.5 data-vertical:h-4 data-vertical:self-center" />
                  <Tooltip>
                    <TooltipTrigger render={<Button variant="ghost" size="icon-sm" className={STRIP_BUTTON} aria-label="Sync from another project" onClick={() => setSyncing(true)} />}>
                      <DownloadCloudIcon />
                    </TooltipTrigger>
                    <TooltipContent>Sync from another project</TooltipContent>
                  </Tooltip>
                </>
              )}
            </IconStrip>
          </HeaderSlot>
          <ScrollArea className="w-64 shrink-0">
            <NamespacesAside service={service} title={units.many} none={units.none} list={data?.namespaces} selected={namespace} onSelect={select} onRefresh={refresh} />
          </ScrollArea>
          <Separator orientation="vertical" />
          <div className="flex min-h-0 min-w-0 flex-1 flex-col">
            {namespace ? (
              <NamespaceView
                key={`${service}/${namespace}`}
                app={app}
                service={service}
                name={namespace}
                refreshKey={refreshKey}
                onDeleted={() => {
                  select(undefined, true);
                  refresh();
                }}
              />
            ) : (
              <Padded>
                <Overview service={service} units={units} list={data?.namespaces} onSelect={select} />
              </Padded>
            )}
          </div>
        </Tabs>
      </div>
    </>
  );
}

/** The namespace or table list: a title with a refresh button, a filter, then one row per entry; the open one is a solid pill. */
function NamespacesAside({
  service,
  title,
  none,
  list,
  selected,
  onSelect,
  onRefresh,
}: {
  service: string;
  title: string;
  none: string;
  list: NamespaceSummary[] | undefined;
  selected: string | undefined;
  onSelect: (name: string | undefined) => void;
  onRefresh: () => void;
}) {
  const [filter, setFilter] = useState("");
  const shown = (list ?? []).filter((n) => n.name.toLowerCase().includes(filter.toLowerCase()));
  return (
    <div className="flex flex-col gap-3 px-3 pb-3">
      <div className="sticky top-0 z-10 -mx-3 flex flex-col gap-3 bg-background px-3 pt-3 pb-1">
        <div className="flex items-center justify-between">
          <span className="text-sm font-medium">{title}</span>
          <IconStrip className="p-[5px]">
            <StripButton label={`Refresh ${title.toLowerCase()}`} onClick={onRefresh}>
              <RefreshCwIcon />
            </StripButton>
          </IconStrip>
        </div>
        <InputGroup>
          <InputGroupAddon>
            <SearchIcon />
          </InputGroupAddon>
          <InputGroupInput value={filter} placeholder={`Filter ${title.toLowerCase()}`} onChange={(e) => setFilter(e.target.value)} />
        </InputGroup>
      </div>
      <button
        className={cn("flex w-full items-center gap-2 rounded-md px-2 py-1.5 text-left text-sm transition-colors hover:bg-muted", !selected && ACTIVE)}
        onClick={() => onSelect(undefined)}
      >
        <DatabaseIcon className="size-3.5 text-muted-foreground" />
        Overview
        {list && <span className="ml-auto text-[11px] text-muted-foreground tabular-nums">{list.length}</span>}
      </button>
      <div className="-mx-1 flex flex-col gap-0.5 px-1">
        {!list && [0, 1, 2].map((i) => <Skeleton key={i} className="h-7 w-full" />)}
        {list && shown.length === 0 && <p className="px-2 text-xs text-muted-foreground">{filter ? "No match." : none}</p>}
        {shown.map((n) => (
          <NamespaceItem key={n.name} item={n} active={selected === n.name} service={service} onSelect={onSelect} />
        ))}
      </div>
    </div>
  );
}

function NamespaceItem({ item, active, service, onSelect }: { item: NamespaceSummary; active: boolean; service: string; onSelect: (name: string) => void }) {
  const ref = useRef<HTMLButtonElement>(null);
  useEffect(() => {
    if (active) ref.current?.scrollIntoView({ block: "nearest" });
  }, [active]);
  return (
    <button
      ref={ref}
      aria-current={active || undefined}
      title={item.bytes != null ? `${size(item.bytes)} · ${service === "turbopuffer" ? "turbopuffer's" : "Postgres's"} estimate` : undefined}
      className={cn("flex w-full scroll-mt-24 items-center gap-2 rounded-md px-2 py-1.5 text-left text-sm transition-colors hover:bg-muted", active && ACTIVE)}
      onClick={() => onSelect(item.name)}
    >
      <Table2Icon className="size-3.5 shrink-0 text-muted-foreground" />
      <span className="min-w-0 flex-1 truncate font-mono text-xs">{item.name}</span>
      {item.rows != null && <span className="shrink-0 text-[11px] text-muted-foreground tabular-nums">~{item.rows.toLocaleString()}</span>}
    </button>
  );
}

function Overview({ service, units, list, onSelect }: { service: string; units: { one: string; many: string; none: string }; list?: NamespaceSummary[]; onSelect: (name: string) => void }) {
  if (!list) return <Skeleton className="h-64 w-full" />;
  if (list.length === 0) {
    return (
      <Empty className="py-16">
        <EmptyHeader>
          <EmptyMedia variant="icon">
            <DatabaseIcon />
          </EmptyMedia>
          <EmptyTitle>{`No ${units.many.toLowerCase()}`}</EmptyTitle>
          <EmptyDescription>{units.none}</EmptyDescription>
        </EmptyHeader>
      </Empty>
    );
  }
  const total = list.reduce((sum, n) => sum + (n.rows ?? 0), 0);
  return (
    <>
      <div>
        <h2 className="text-lg font-medium">{serviceLabel(service)}</h2>
        <p className="text-sm text-muted-foreground">
          {list.length} {list.length === 1 ? units.one : units.one + "s"} · about {total.toLocaleString()} documents. Pick one to browse its documents, search it, or plot its vectors.
        </p>
      </div>
      <div className="grid gap-3 sm:grid-cols-2 xl:grid-cols-3">
        {list.map((n) => (
          <button key={n.name} className="flex flex-col gap-1 rounded-lg border p-3 text-left transition-colors hover:bg-muted" onClick={() => onSelect(n.name)}>
            <span className="truncate font-mono text-sm">{n.name}</span>
            <span className="text-xs text-muted-foreground">
              {n.rows != null ? `${n.rows.toLocaleString()} rows` : "—"}
              {n.bytes != null ? ` · ${size(n.bytes)}` : ""}
            </span>
          </button>
        ))}
      </div>
    </>
  );
}

/** One namespace: a header with what it holds, then the top-bar tab's panel. */
function NamespaceView({ app, service, name, refreshKey, onDeleted }: { app: string; service: string; name: string; refreshKey: number; onDeleted: () => void }) {
  const info = useLoad<NamespaceInfo>(() => api.vectorNamespace(app, service, name), [app, service, name, refreshKey]);
  const data = info.data;
  return (
    <>
      <div className="flex shrink-0 flex-wrap items-center gap-x-3 gap-y-1 border-b px-4 py-2 md:px-6">
        <span className="font-mono text-sm font-medium">{name}</span>
        {data?.rows != null && <span className="text-xs text-muted-foreground">{data.rows.toLocaleString()} rows</span>}
        {data?.vector && (
          <Badge variant="secondary" className="font-mono">
            {data.vector} · {data.dims} dims
          </Badge>
        )}
        {data?.updatedAt && <span className="text-xs text-muted-foreground">updated {new Date(data.updatedAt).toLocaleString()}</span>}
        {data?.deletable && (
          <ConfirmButton
            title={`Delete ${name}?`}
            description="Deletes the namespace and every document in it. turbopuffer cannot recover it."
            confirmLabel="Delete namespace"
            destructive
            variant="outline"
            size="sm"
            className="ml-auto"
            onConfirm={async () => {
              await api.vectorDelete(app, name);
              toast.success(`Deleted ${name}`);
              onDeleted();
            }}
          >
            <Trash2Icon />
            Delete
          </ConfirmButton>
        )}
      </div>
      {info.error && (
        <div className="p-4">
          <ErrorAlert message={info.error} />
        </div>
      )}
      {!data && !info.error && (
        <Padded>
          <Skeleton className="h-40" />
        </Padded>
      )}
      {data && (
        <>
          <TabsContent value="rows" className={PANEL}>
            <Padded>
              <RowsTab app={app} service={service} namespace={name} />
            </Padded>
          </TabsContent>
          <TabsContent value="search" className={PANEL}>
            <Padded>
              <SearchTab app={app} service={service} info={data} />
            </Padded>
          </TabsContent>
          <TabsContent value="plot" className={PANEL}>
            <Padded>
              <PlotTab app={app} service={service} info={data} />
            </Padded>
          </TabsContent>
          <TabsContent value="schema" className={PANEL}>
            <Padded>
              <ul className="flex flex-col gap-1 font-mono text-xs">
                {data.attributes.map((a) => (
                  <li key={a.name} className="flex gap-3">
                    <span>{a.name}</span>
                    <span className="text-muted-foreground">{a.type}</span>
                  </li>
                ))}
              </ul>
            </Padded>
          </TabsContent>
        </>
      )}
    </>
  );
}

function Padded({ children }: { children: ReactNode }) {
  return (
    <ScrollArea className="min-h-0 flex-1">
      <div className="flex min-w-0 flex-col gap-6 p-4 md:p-6">{children}</div>
    </ScrollArea>
  );
}

/** An icon-only tab for the top-bar strip, named by its tooltip and aria-label. */
function TabIcon({ value, label, icon }: { value: string; label: string; icon: ReactNode }) {
  return (
    <Tooltip>
      <TooltipTrigger render={<TabsTrigger value={value} aria-label={label} className="aspect-square px-0" />}>{icon}</TooltipTrigger>
      <TooltipContent>{label}</TooltipContent>
    </Tooltip>
  );
}
