import type { RouteObject } from "react-router";
import { Layout } from "./layout/Layout";
import { Issuers } from "./screens/Issuers";
import { NotFound } from "./screens/NotFound";
import { Overview } from "./screens/Overview";
import { RouteError } from "./screens/RouteError";
import { Saf } from "./screens/Saf";
import { TransactionDetail } from "./screens/TransactionDetail";
import { Transactions } from "./screens/Transactions";

export const routes: RouteObject[] = [
  {
    path: "/",
    element: <Layout />,
    children: [
      {
        // Inside the layout, so that the navigation stays when a screen fails.
        errorElement: <RouteError />,
        children: [
          { index: true, element: <Overview /> },
          { path: "transactions", element: <Transactions /> },
          { path: "transactions/:id", element: <TransactionDetail /> },
          { path: "saf", element: <Saf /> },
          { path: "issuers", element: <Issuers /> },
          { path: "*", element: <NotFound /> },
        ],
      },
    ],
  },
];
