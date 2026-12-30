import type { ReactNode } from "react";

/** The frame of a screen: its title, on the page and in the browser's tab. */
export function Screen({ title, children }: { title: string; children: ReactNode }) {
  return (
    <>
      <title>{`${title} – Card switch`}</title>
      <h1>{title}</h1>
      {children}
    </>
  );
}
