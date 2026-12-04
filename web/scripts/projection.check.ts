// Checks the 2D projection without a browser: `npm run check:projection` (Node strips the types).
import assert from "node:assert/strict";
import { pca, project } from "../src/lib/projection.ts";

// Two clusters 12 apart along one direction of 40-D space, with a little noise on every axis.
let seed = 7;
const noise = () => ((seed = (seed * 16807) % 2147483647) / 2147483647 - 0.5) * 0.4;
const direction = Array.from({ length: 40 }, (_, j) => (j % 2 === 0 ? 1 : -1) / Math.sqrt(40));
const vectors = Array.from({ length: 60 }, (_, i) => direction.map((d) => d * (i < 30 ? 0 : 12) + noise()));

const points = pca(vectors);
assert.equal(points.length, 60);

// The first axis tells the clusters apart, whichever way it points.
const first = points.slice(0, 30).map((p) => p[0]);
const second = points.slice(30).map((p) => p[0]);
const mean = (xs: number[]) => xs.reduce((a, b) => a + b, 0) / xs.length;
assert.ok(Math.abs(mean(first) - mean(second)) > 8, "clusters are far apart on the first axis");
assert.ok(Math.max(...first) < Math.min(...second) || Math.min(...first) > Math.max(...second), "clusters do not overlap");

// The second axis holds only noise: far less spread than the first.
const spread = (xs: number[]) => Math.max(...xs) - Math.min(...xs);
assert.ok(spread(points.map((p) => p[1])) < spread(points.map((p) => p[0])) / 4, "second axis is the small one");

// Same data, same picture.
assert.deepEqual(pca(vectors), points);

// Degenerate inputs do not throw.
assert.deepEqual(pca([]), []);
assert.equal(pca([[1, 2, 3]]).length, 1);
assert.equal(pca(Array.from({ length: 5 }, () => [1, 1, 1])).length, 5);

// pca is what `project` runs for the pca option.
assert.deepEqual(await project("pca", vectors), points);

console.log("projection checks passed");
