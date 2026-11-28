import clsx from './clsx-2.1.1/clsx.mjs';
import clone from './just-clone-6.2.0/index.mjs';
interface Row { id: number; tags: string[]; }
const original: Row = {id: 12, tags: ["new"]};
const copy: Row = clone(original);
copy.tags.push("sale");
print(clsx("row", copy.tags, {selected: copy.id === 12, hidden: false}), original.tags.length);
