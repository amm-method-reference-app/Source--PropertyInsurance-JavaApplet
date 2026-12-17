# Architecture

```text
Java 6 applet -> HTTP/JSON gateway -> Dispatcher -> Module -> Service -> JDBC -> Apache Derby
                       |                 |
                    session auth       audit/logging
```

## Module map

| Area | Implementation |
|---|---|
| API | `web.ApiServlet`, `Gateway`, `Dispatcher`, `ApiException` |
| Security | `auth`, `Users`, `Passwords`, `Sessions`, role permissions |
| Customers/properties | `customer.CustomerModule`, `customer.PropertyModule` |
| Policies/rating/underwriting | `policy.*`, `uw.UwModule`, `RatingEngine` |
| Claims/subrogation/fraud | `claim.*`, `ClaimService`, `FraudEngine` |
| Billing/commissions/reinsurance | `billing.*`, `reins.*` |
| Documents/workflow/reports | `docs.*`, `workflow.*`, `report.ReportModule` |
| Administration/batch | `admin.*`, `jobs.*`, `JobRunner`, `Scheduler` |
| Demo tools | `DatabaseTool`, `DemoSeeder` |

The applet imports no server classes and makes no database connection. All protected operations pass through
`Dispatcher.dispatch`, which resolves the in-memory session, loads the user and roles, checks the named permission,
opens a JDBC transaction, invokes the module, commits or rolls back, and writes audit/error records.
