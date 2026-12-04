/** Flattening vectors to 2D for the explorer's scatter plot. */
export type Projection = "pca" | "umap";

export type Point2D = [number, number];

const PCA_ITERATIONS = 40;
const UMAP_NEIGHBORS = 15;
/** Fewer than the library's 500: enough for the couple of thousand points the explorer plots, and a lot quicker. */
const UMAP_EPOCHS = 200;

/** The vectors' first two principal components, by power iteration, so no matrix library is needed. Same data, same picture. */
export function pca(vectors: number[][]): Point2D[] {
  const n = vectors.length;
  const d = vectors[0]?.length ?? 0;
  if (n === 0 || d === 0) return [];
  const mean = new Float64Array(d);
  for (const row of vectors) for (let j = 0; j < d; j++) mean[j]! += row[j]! / n;
  const data = vectors.map((row) => Float64Array.from(row, (value, j) => value - mean[j]!));

  const axes: Float64Array[] = [];
  for (let component = 0; component < 2; component++) {
    // A fixed, uneven start keeps the result repeatable without being orthogonal to an axis by accident.
    let axis = Float64Array.from({ length: d }, (_, j) => Math.sin(j * 12.9898 + component * 78.233) + 1.5);
    for (let iteration = 0; iteration < PCA_ITERATIONS; iteration++) {
      const next = new Float64Array(d);
      for (const row of data) {
        let dot = 0;
        for (let j = 0; j < d; j++) dot += row[j]! * axis[j]!;
        for (let j = 0; j < d; j++) next[j]! += dot * row[j]!;
      }
      // Take out what the first axis already explains, so the second one is a different direction.
      if (component === 1) {
        let overlap = 0;
        for (let j = 0; j < d; j++) overlap += next[j]! * axes[0]![j]!;
        for (let j = 0; j < d; j++) next[j]! -= overlap * axes[0]![j]!;
      }
      let norm = 0;
      for (let j = 0; j < d; j++) norm += next[j]! * next[j]!;
      norm = Math.sqrt(norm);
      if (norm === 0) break;
      for (let j = 0; j < d; j++) next[j]! /= norm;
      axis = next;
    }
    axes.push(axis);
  }
  return data.map((row) => {
    let x = 0;
    let y = 0;
    for (let j = 0; j < d; j++) {
      x += row[j]! * axes[0]![j]!;
      y += row[j]! * axes[1]![j]!;
    }
    return [x, y] as Point2D;
  });
}

/** UMAP (umap-js), loaded on first use. Slower than PCA and a little different on every run. [onProgress] gets 0..1. */
export async function umap(vectors: number[][], onProgress?: (done: number) => void): Promise<Point2D[]> {
  if (vectors.length < 3) return pca(vectors);
  const { UMAP } = await import("umap-js");
  const model = new UMAP({
    nComponents: 2,
    nNeighbors: Math.max(2, Math.min(UMAP_NEIGHBORS, vectors.length - 1)),
    minDist: 0.1,
    nEpochs: UMAP_EPOCHS,
  });
  return (await model.fitAsync(vectors, (epoch) => onProgress?.(epoch / UMAP_EPOCHS))) as Point2D[];
}

export async function project(method: Projection, vectors: number[][], onProgress?: (done: number) => void): Promise<Point2D[]> {
  return method === "umap" ? umap(vectors, onProgress) : pca(vectors);
}
