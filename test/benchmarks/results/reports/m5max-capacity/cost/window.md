# The host during each measurement of cost

200 samples. Other CPU and containers in cores, mean / max over the measurement; the allowed JVMs' CPU at its highest sample.

| Measurement | From | To | Other CPU | Busiest container | Allowed JVMs | Other JVMs | Verdict |
| --- | ---: | ---: | ---: | ---: | ---: | --- | --- |
| m5max-capacity-cost-pg/d1-head-e1-4020 | 1796908865 | 1796908986 | 0.07 / 0.15 | 0.00 | 0.00 | none | ok |
| m5max-capacity-cost-pg/d2-head-e1-12070 | 1796908991 | 1796909112 | 0.09 / 0.39 | 0.00 | 0.00 | none | ok |
| m5max-capacity-cost-pg/d3-head-e3-890 | 1796909116 | 1796909238 | 0.04 / 0.09 | 0.00 | 0.42 | none | ok |
| m5max-capacity-cost-pg/d4-head-e3-2680 | 1796909243 | 1796909365 | 0.05 / 0.15 | 0.00 | 0.00 | none | ok |
| m5max-capacity-cost-pg/d5-head-e1-large-2010 | 1796909369 | 1796909491 | 0.07 / 0.15 | 0.00 | 0.00 | 69792 | other JVMs ran (pids 69792) |
| m5max-capacity-cost-pg/d6-head-e1-large-6040 | 1796909495 | 1796909618 | 0.10 / 0.25 | 0.00 | 0.01 | none | ok |
| m5max-capacity-cost-mongo/d1-head-e1-2770 | 1796909623 | 1796909733 | 0.08 / 0.17 | 0.00 | 0.00 | none | ok |
| m5max-capacity-cost-mongo/d2-head-e1-8320 | 1796909738 | 1796909847 | 0.11 / 0.28 | 0.00 | 0.01 | none | ok |
| m5max-capacity-cost-mongo/d3-head-e3-650 | 1796909852 | 1796909963 | 0.08 / 0.13 | 0.00 | 0.02 | none | ok |
| m5max-capacity-cost-mongo/d4-head-e3-1950 | 1796909968 | 1796910078 | 0.15 / 0.45 | 0.00 | 0.00 | none | ok |
| m5max-capacity-cost-mongo/d5-head-e1-large-1390 | 1796910082 | 1796910192 | 0.15 / 0.49 | 0.00 | 0.00 | none | ok |
| m5max-capacity-cost-mongo/d6-head-e1-large-4160 | 1796910197 | 1796910307 | 0.08 / 0.34 | 0.00 | 0.00 | none | ok |
| m5max-capacity-cost-mongo/d7-head-e2-1390 | 1796910312 | 1796910422 | 0.08 / 0.19 | 0.00 | 0.00 | none | ok |
| m5max-capacity-cost-mongo/d8-head-e2-4160 | 1796910427 | 1796910538 | 0.13 / 0.40 | 0.00 | 0.00 | none | ok |
| m5max-capacity-cost-mixed-pg/d1-head-mixed-4020 | 1796910543 | 1796910664 | 0.08 / 0.14 | 0.00 | 0.00 | none | ok |
| m5max-capacity-cost-mixed-pg/d2-head-mixed-12070 | 1796910669 | 1796910790 | 0.13 / 0.61 | 0.00 | 0.00 | 80603 | other JVMs ran (pids 80603) |
| m5max-capacity-cost-mixed-mongo/d1-head-mixed-2770 | 1796910795 | 1796910905 | 0.04 / 0.08 | 0.00 | 0.00 | none | ok |
| m5max-capacity-cost-mixed-mongo/d2-head-mixed-8320 | 1796910909 | 1796911019 | 0.08 / 0.14 | 0.00 | 0.00 | none | ok |
| m5max-capacity-cost-pg-e2-trial/d1-head-e2-2010 | 1796911024 | 1796911145 | 0.05 / 0.08 | 0.00 | 0.00 | none | ok |
| m5max-capacity-cost-pg-e2-trial/d2-head-e2-6040 | 1796911150 | 1796911271 | 0.09 / 0.25 | 0.00 | 0.00 | none | ok |

20 measurements; void or disturbed: m5max-capacity-cost-pg/d5-head-e1-large-2010, m5max-capacity-cost-mixed-pg/d2-head-mixed-12070.
