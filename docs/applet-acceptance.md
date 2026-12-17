# Applet acceptance checklist

All rows are **Not run** until a recorded `appletviewer` or approved Java 6 browser session has been completed.

| Flow | Steps | Recorded result |
|---|---|---|
| Login | Seed the database, sign in with a generated credential, verify forced password change | **Not run** |
| Wrong password | Enter a wrong password and verify lockout response | **Not run** |
| Authorization denial | As an AGENT open ADMIN or call an unpermitted action | **Not run** |
| Customer/property | Create a synthetic customer and property | **Not run** |
| Quote/bind | Create a quote, bind it and verify policy status | **Not run** |
| Claim | File FNOL, reserve and pay through the claim screens | **Not run** |
| Report | Run a report and export CSV | **Not run** |
| Server unavailable | Stop Tomcat and observe the safe connection error | **Not run** |
| Restart persistence | Restart Tomcat/Derby and verify the seeded data remains | **Not run** |
