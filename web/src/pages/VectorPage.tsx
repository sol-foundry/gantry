import { useState } from "react";
import { DatabaseIcon, Trash2Icon } from "lucide-react";
import { toast } from "sonner";
import { api } from "@/api";
import { ConfirmButton, ErrorAlert, PageHeader } from "@/components/common";
import { PlotTab } from "@/components/vector/PlotTab";
import { RowsTab } from "@/components/vector/RowsTab";
import { SearchTab } from "@/components/vector/SearchTab";
import { SyncDialog } from "@/components/vector/SyncDialog";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from "@/components/ui/card";
import { Empty, EmptyDescription, EmptyHeader, EmptyMedia, EmptyTitle } from "@/components/ui/empty";
import { Skeleton } from "@/components/ui/skeleton";
import { Tabs, TabsContent, TabsList, TabsTrigger } from "@/components/ui/tabs";
import { useLoad } from "@/hooks";
import { HeaderSlot } from "@/lib/header";
import { href } from "@/lib/router";
import { ServiceIcon } from "@/lib/services";
import { cn } from "@/lib/utils";
import type { NamespaceInfo } from "@/types";

function size(bytes?: number | null): string {
  if (bytes === null || bytes === undefined) return "";
  if (bytes < 1024) return `${bytes} B`;
  const units = ["KB", "MB", "GB", "TB"];
  let value = bytes / 1024;
  let unit = 0;
  while (value >= 1024 && unit < units.length - 1) (value /= 1024), unit++;
  return `${value.toFixed(value < 10 ? 1 : 0)} ${units[unit]}`;
}

const LABELS: Record<string, { store: string; unit: string }> = {
  turbopuffer: { store: "turbopuffer", unit: "Namespaces" },
  postgres: { store: "pgvector", unit: "Tables" },
};

/** The vector stores an app has: its turbopuffer service, and its Postgres when pgvector is on. */
export function VectorPage({ app, service }: { app: string; service?: string }) {
  const status = useLoad(() => api.status(app), [app]);
  if (status.error) return <ErrorAlert message={status.error} />;
  if (!status.data) return <Skeleton className="h-40" />;
  const stores = status.data.services.filter((s) => s.id === "turbopuffer" || (s.id === "postgres" && s.options.pgvector === "true")).map((s) => s.id);
  if (stores.length === 0) {
    return (
      <Empty className="py-16">
        <EmptyHeader>
          <EmptyMedia variant="icon">
            <DatabaseIcon />
          </EmptyMedia>
          <EmptyTitle>No vector store in this app</EmptyTitle>
          <EmptyDescription>Add the turbopuffer service, or turn on the pgvector option of the postgres service.</EmptyDescription>
        </EmptyHeader>
      </Empty>
    );
  }
  const current = service && stores.includes(service) ? service : stores[0]!;
  return <VectorExplorerPage key={`${app}/${current}`} app={app} service={current} stores={stores} />;
}

function VectorExplorerPage({ app, service, stores }: { app: string; service: string; stores: string[] }) {
  const namespaces = useLoad(() => api.vectorNamespaces(app, service), [app, service]);
  const [selected, setSelected] = useState<string>();
  const label = LABELS[service]!;

  return (
    <>
      <HeaderSlot slot="crumb">
        <ServiceIcon id={service} className="size-4 shrink-0" />
        <span>Vector explorer</span>
        <span className="text-muted-foreground">({label.store})</span>
      </HeaderSlot>
      <PageHeader
        icon={<ServiceIcon id={service} className="size-5" />}
        title="Vector explorer"
        description={
          service === "turbopuffer"
            ? namespaces.data
              ? `turbopuffer namespaces starting with “${namespaces.data.prefix}”, the app's own.`
              : "turbopuffer namespaces of this app."
            : "Tables of the app's Postgres that have a vector column. Read only."
        }
        actions={
          <div className="flex flex-wrap items-center gap-2">
            {stores.length > 1 &&
              stores.map((id) => (
                <Button key={id} size="sm" variant={id === service ? "default" : "outline"} render={<a href={href.table(app, "vector", [id])} />}>
                  {LABELS[id]!.store}
                </Button>
              ))}
            {service === "turbopuffer" && namespaces.data && <SyncDialog app={app} prefix={namespaces.data.prefix} onFinished={namespaces.reload} />}
          </div>
        }
      />
      <div className="grid items-start gap-6 lg:grid-cols-[18rem_minmax(0,1fr)]">
        <Card size="sm">
          <CardHeader>
            <CardTitle>{label.unit}</CardTitle>
            <CardDescription>{service === "turbopuffer" ? "Rows and size are turbopuffer's approximations." : "Row counts are Postgres's estimates."}</CardDescription>
          </CardHeader>
          <CardContent className="flex flex-col gap-2">
            <ErrorAlert message={namespaces.error} />
            {namespaces.data === undefined && !namespaces.error && [0, 1, 2].map((i) => <Skeleton key={i} className="h-10" />)}
            {namespaces.data?.namespaces.length === 0 && (
              <p className="py-4 text-center text-sm text-muted-foreground">
                {service === "turbopuffer"
                  ? "No namespaces yet. Your app creates one with its first write."
                  : "No table has a vector column yet. Create one with a migration: embedding vector(1536)."}
              </p>
            )}
            <ul className="flex flex-col gap-0.5">
              {namespaces.data?.namespaces.map((n) => (
                <li key={n.name}>
                  <button
                    type="button"
                    onClick={() => setSelected(n.name)}
                    className={cn(
                      "flex w-full flex-col gap-0.5 rounded-md px-2 py-1.5 text-left transition-colors hover:bg-muted",
                      selected === n.name && "bg-muted ring-1 ring-border",
                    )}
                  >
                    <span className="truncate font-mono text-sm">{n.name}</span>
                    <span className="text-xs text-muted-foreground">
                      {n.rows != null ? `${n.rows.toLocaleString()} rows` : "—"}
                      {n.bytes != null ? ` · ${size(n.bytes)}` : ""}
                    </span>
                  </button>
                </li>
              ))}
            </ul>
            {namespaces.data?.truncated && <p className="text-xs text-muted-foreground">Only the first 200 namespaces are listed.</p>}
          </CardContent>
        </Card>
        {selected ? (
          <NamespaceDetail
            key={`${service}/${selected}`}
            app={app}
            service={service}
            name={selected}
            onDeleted={() => {
              setSelected(undefined);
              namespaces.reload();
            }}
          />
        ) : (
          <Card>
            <CardContent className="flex flex-1 items-center justify-center">
              <Empty className="py-8">
                <EmptyHeader>
                  <EmptyMedia variant="icon">
                    <DatabaseIcon />
                  </EmptyMedia>
                  <EmptyTitle>Nothing selected</EmptyTitle>
                  <EmptyDescription>Pick one to browse its documents, search it, or plot its vectors.</EmptyDescription>
                </EmptyHeader>
              </Empty>
            </CardContent>
          </Card>
        )}
      </div>
    </>
  );
}

function NamespaceDetail({ app, service, name, onDeleted }: { app: string; service: string; name: string; onDeleted: () => void }) {
  const info = useLoad<NamespaceInfo>(() => api.vectorNamespace(app, service, name), [app, service, name]);
  return (
    <Card>
      <CardHeader>
        <CardTitle className="font-mono">{name}</CardTitle>
        <CardDescription className="flex flex-wrap items-center gap-2">
          {info.data?.rows != null && <span>{info.data.rows.toLocaleString()} rows</span>}
          {info.data?.vector && (
            <Badge variant="secondary" className="font-mono">
              {info.data.vector} · {info.data.dims} dims
            </Badge>
          )}
          {info.data?.updatedAt && <span>updated {new Date(info.data.updatedAt).toLocaleString()}</span>}
        </CardDescription>
        {info.data?.deletable && (
          <div className="col-start-2 row-span-2 row-start-1 self-start justify-self-end">
            <ConfirmButton
              title={`Delete ${name}?`}
              description="Deletes the namespace and every document in it. turbopuffer cannot recover it."
              confirmLabel="Delete namespace"
              destructive
              variant="outline"
              size="sm"
              onConfirm={async () => {
                await api.vectorDelete(app, name);
                toast.success(`Deleted ${name}`);
                onDeleted();
              }}
            >
              <Trash2Icon />
              Delete
            </ConfirmButton>
          </div>
        )}
      </CardHeader>
      <CardContent className="flex flex-col gap-3">
        <ErrorAlert message={info.error} />
        {info.data === undefined && !info.error && <Skeleton className="h-40" />}
        {info.data && (
          <Tabs defaultValue="rows">
            <TabsList>
              <TabsTrigger value="rows">Rows</TabsTrigger>
              <TabsTrigger value="search">Search</TabsTrigger>
              <TabsTrigger value="plot">Plot</TabsTrigger>
              <TabsTrigger value="schema">Schema</TabsTrigger>
            </TabsList>
            <TabsContent value="rows">
              <RowsTab app={app} service={service} namespace={name} />
            </TabsContent>
            <TabsContent value="search">
              <SearchTab app={app} service={service} info={info.data} />
            </TabsContent>
            <TabsContent value="plot">
              <PlotTab app={app} service={service} info={info.data} />
            </TabsContent>
            <TabsContent value="schema">
              <ul className="flex flex-col gap-1 font-mono text-xs">
                {info.data.attributes.map((a) => (
                  <li key={a.name} className="flex gap-3">
                    <span>{a.name}</span>
                    <span className="text-muted-foreground">{a.type}</span>
                  </li>
                ))}
              </ul>
            </TabsContent>
          </Tabs>
        )}
      </CardContent>
    </Card>
  );
}
