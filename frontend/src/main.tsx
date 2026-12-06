import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import { BrowserRouter, Navigate, Route, Routes } from "react-router";
import { ApiError } from "./api/client";
import { Layout } from "./components/Layout";
import { AccountDetailPage } from "./pages/AccountDetailPage";
import { AccountsPage } from "./pages/AccountsPage";
import { ApprovalsPage } from "./pages/ApprovalsPage";
import { InstancePage } from "./pages/InstancePage";
import { LabellingProjectPage } from "./pages/LabellingProjectPage";
import { LabellingProjectsPage } from "./pages/LabellingProjectsPage";
import { LabellingWorkPage } from "./pages/LabellingWorkPage";
import { LoginPage } from "./pages/LoginPage";
import { RateLimitPage } from "./pages/RateLimitPage";
import { ReconciliationPage } from "./pages/ReconciliationPage";
import { SettlementPage } from "./pages/SettlementPage";
import { TransactionPage } from "./pages/TransactionPage";
import { TransferPage } from "./pages/TransferPage";
import { WorkflowAdminPage } from "./pages/WorkflowAdminPage";
import { WorkflowsPage } from "./pages/WorkflowsPage";
import "./styles.css";

const queryClient = new QueryClient({
  defaultOptions: {
    queries: {
      staleTime: 10_000,
      // Don't retry client errors (403, 404, ...): they won't change on retry.
      retry: (failures, error) => !(error instanceof ApiError && error.status < 500) && failures < 2,
    },
  },
});

createRoot(document.getElementById("root")!).render(
  <StrictMode>
    <QueryClientProvider client={queryClient}>
      <BrowserRouter>
        <Routes>
          <Route path="/login" element={<LoginPage />} />
          <Route element={<Layout />}>
            <Route path="/accounts" element={<AccountsPage />} />
            <Route path="/accounts/:id" element={<AccountDetailPage />} />
            <Route path="/transactions/:id" element={<TransactionPage />} />
            <Route path="/transfers" element={<TransferPage />} />
            <Route path="/reconciliation" element={<ReconciliationPage />} />
            <Route path="/reconciliation/settlements/:id" element={<SettlementPage />} />
            <Route path="/rate-limits" element={<RateLimitPage />} />
            <Route path="/workflows" element={<WorkflowsPage />} />
            <Route path="/workflows/:id" element={<InstancePage />} />
            <Route path="/approvals" element={<ApprovalsPage />} />
            <Route path="/workflow-admin" element={<WorkflowAdminPage />} />
            <Route path="/labelling" element={<LabellingProjectsPage />} />
            <Route path="/labelling/projects/:id" element={<LabellingProjectPage />} />
            <Route path="/labelling/work" element={<LabellingWorkPage />} />
          </Route>
          <Route path="*" element={<Navigate to="/accounts" replace />} />
        </Routes>
      </BrowserRouter>
    </QueryClientProvider>
  </StrictMode>,
);
