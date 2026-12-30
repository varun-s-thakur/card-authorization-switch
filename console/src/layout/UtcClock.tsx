import { useEffect, useState } from "react";
import { formatClock } from "../format/time";
import styles from "./Layout.module.css";

export function UtcClock() {
  const [now, setNow] = useState(() => new Date());
  useEffect(() => {
    const timer = window.setInterval(() => {
      setNow(new Date());
    }, 1000);
    return () => {
      window.clearInterval(timer);
    };
  }, []);
  return (
    <p className={styles.clock}>
      UTC <time dateTime={now.toISOString()}>{formatClock(now)}</time>
    </p>
  );
}
