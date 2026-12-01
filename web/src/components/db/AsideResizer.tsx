import { useState } from "react";
import { cn } from "@/lib/utils";

const STORAGE_KEY = "gantry.tablesAsideWidth";
const DEFAULT_WIDTH = 256;
const MIN_WIDTH = 180;
const MAX_WIDTH = 640;
const KEY_STEP = 16;

const clamp = (width: number) => Math.round(Math.min(MAX_WIDTH, Math.max(MIN_WIDTH, width)));

function stored(): number {
  try {
    const value = Number(localStorage.getItem(STORAGE_KEY));
    return value ? clamp(value) : DEFAULT_WIDTH;
  } catch {
    return DEFAULT_WIDTH;
  }
}

function store(width: number) {
  try {
    localStorage.setItem(STORAGE_KEY, String(width));
  } catch {
    // Not remembered, but still applied for this visit.
  }
}

/** The tables sidebar's width, remembered across visits and databases. */
export function useAsideWidth() {
  const [width, setWidth] = useState(stored);
  const change = (next: number) => {
    const clamped = clamp(next);
    setWidth(clamped);
    store(clamped);
  };
  return [width, change] as const;
}

/**
 * The line between the tables sidebar and the pane: drag it to resize the sidebar, double-click to reset it, or focus
 * it and use ← / →.
 */
export function AsideResizer({ width, onChange }: { width: number; onChange: (width: number) => void }) {
  const [dragging, setDragging] = useState(false);

  const onPointerDown = (e: React.PointerEvent<HTMLDivElement>) => {
    if (e.button !== 0) return;
    e.preventDefault();
    const startX = e.clientX;
    const startWidth = width;
    const handle = e.currentTarget;
    handle.setPointerCapture(e.pointerId);
    setDragging(true);
    const move = (ev: PointerEvent) => onChange(startWidth + ev.clientX - startX);
    const up = () => {
      setDragging(false);
      handle.removeEventListener("pointermove", move);
      handle.removeEventListener("pointerup", up);
      handle.removeEventListener("pointercancel", up);
    };
    handle.addEventListener("pointermove", move);
    handle.addEventListener("pointerup", up);
    handle.addEventListener("pointercancel", up);
  };

  return (
    <div
      role="separator"
      aria-orientation="vertical"
      aria-label="Resize tables sidebar"
      aria-valuenow={width}
      aria-valuemin={MIN_WIDTH}
      aria-valuemax={MAX_WIDTH}
      tabIndex={0}
      title="Drag to resize · double-click to reset"
      onPointerDown={onPointerDown}
      onDoubleClick={() => onChange(DEFAULT_WIDTH)}
      onKeyDown={(e) => {
        if (e.key === "ArrowLeft") onChange(width - KEY_STEP);
        else if (e.key === "ArrowRight") onChange(width + KEY_STEP);
        else return;
        e.preventDefault();
      }}
      // A wide, invisible grab area centered on a 1px line, which thickens while hovered or dragged.
      className={cn(
        "group/resizer relative z-10 -mx-1.5 w-3 shrink-0 cursor-col-resize touch-none outline-none select-none",
        "before:absolute before:inset-y-0 before:left-1/2 before:w-px before:-translate-x-1/2 before:bg-border before:transition-all",
        "hover:before:w-0.5 hover:before:bg-primary/60 focus-visible:before:w-0.5 focus-visible:before:bg-primary",
        dragging && "before:w-0.5 before:bg-primary",
      )}
    />
  );
}
