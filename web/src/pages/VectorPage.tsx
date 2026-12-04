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
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from "@/components/ui/card";
import { Empty, EmptyDescription, EmptyHeader, EmptyMedia, EmptyTitle } from "@/components/ui/empty";
import { Skeleton } from "@/components/ui/skeleton";
import { Tabs, TabsContent, TabsList, TabsTrigger } from "@/components/ui/tabs";
import { useLoad } from "@/hooks";
import { HeaderSlot } from "@/lib/header";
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

/** The app's turbopuffer namespaces: browse documents, search them, and see them as a 2D map. */
export function VectorPage({ app }: { app: string }) {
  const namespaces = useLoad(() => api.vectorNamespaces(app), [app]);
  const [selected, setSelected] = useState<string>();

  return (
    <>
      <HeaderSlot slot="crumb">
        <ServiceIcon id="turbopuffer" className="size-4 shrink-0" />
        <span>Vector explorer</span>
        <span className="text-muted-foreground">(turbopuffer)</span>
      </HeaderSlot>
      <PageHeader
        icon={<ServiceIcon id="turbopuffer" className="size-5" />}
        title="Vector explorer"
        description={
          namespaces.data
            ? `turbopuffer namespaces starting with “${namespaces.data.prefix}”, the app's own.`
            : "turbopuffer namespaces of this app."
        }
        actions={namespaces.data ? <SyncDialog app={app} prefix={namespaces.data.prefix} onFinished={namespaces.reload} /> : undefined}
      />
      <div className="grid items-start gap-6 lg:grid-cols-[18rem_minmax(0,1fr)]">
        <Card size="sm">
          <CardHeader>
            <CardTitle>Namespaces</CardTitle>
            <CardDescription>Rows and size are turbopuffer's approximations.</CardDescription>
          </CardHeader>
          <CardContent className="flex flex-col gap-2">
            <ErrorAlert message={namespaces.error} />
            {namespaces.data === undefined && !namespaces.error && [0, 1, 2].map((i) => <Skeleton key={i} className="h-10" />)}
            {namespaces.data?.namespaces.length === 0 && (
              <p className="py-4 text-center text-sm text-muted-foreground">No namespaces yet. Your app creates one with its first write.</p>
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
            key={selected}
            app={app}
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
                  <EmptyTitle>No namespace selected</EmptyTitle>
                  <EmptyDescription>Pick a namespace to browse its documents, search it, or plot its vectors.</EmptyDescription>
                </EmptyHeader>
              </Empty>
            </CardContent>
          </Card>
        )}
      </div>
    </>
  );
}

function NamespaceDetail({ app, name, onDeleted }: { app: string; name: string; onDeleted: () => void }) {
  const info = useLoad<NamespaceInfo>(() => api.vectorNamespace(app, name), [app, name]);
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
              <RowsTab app={app} namespace={name} />
            </TabsContent>
            <TabsContent value="search">
              <SearchTab app={app} info={info.data} />
            </TabsContent>
            <TabsContent value="plot">
              <PlotTab app={app} info={info.data} />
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
