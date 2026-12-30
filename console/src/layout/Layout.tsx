import { useRef } from "react";
import { NavLink, Outlet } from "react-router";
import styles from "./Layout.module.css";
import { UtcClock } from "./UtcClock";

const SCREENS = [
  { to: "/", name: "Overview" },
  { to: "/transactions", name: "Transactions" },
  { to: "/saf", name: "Store-and-forward" },
  { to: "/issuers", name: "Issuers" },
];

export function Layout() {
  const content = useRef<HTMLElement>(null);
  return (
    <>
      {/* Focus is moved by hand, so that the address keeps the search and gets no "#content". */}
      <a
        className={styles.skip}
        href="#content"
        onClick={(event) => {
          event.preventDefault();
          content.current?.focus();
        }}
      >
        Skip to content
      </a>
      <header className={styles.header}>
        <p className={styles.name}>Card switch</p>
        <nav aria-label="Screens">
          <ul className={styles.links}>
            {SCREENS.map((screen) => (
              <li key={screen.to}>
                <NavLink to={screen.to} end={screen.to === "/"}>
                  {screen.name}
                </NavLink>
              </li>
            ))}
          </ul>
        </nav>
        <UtcClock />
      </header>
      <main className={styles.content} id="content" ref={content} tabIndex={-1}>
        <Outlet />
      </main>
    </>
  );
}
