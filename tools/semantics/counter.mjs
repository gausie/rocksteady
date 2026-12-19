import {read} from "./view.mjs";
export let value = 40;
export function increment() { return ++value; }
export function fromCycle() { return read(); }
export const token = {};
