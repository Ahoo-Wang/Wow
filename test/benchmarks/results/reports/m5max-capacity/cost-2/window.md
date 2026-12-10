# The host during each measurement of cost

203 samples. Other CPU and containers in cores, mean / max over the measurement; the allowed JVMs' CPU at its highest sample.

| Measurement | From | To | Other CPU | Busiest container | Allowed JVMs | Other JVMs | Verdict |
| --- | ---: | ---: | ---: | ---: | ---: | --- | --- |
| m5max-capacity-cost-pg/d1-head-e1-4020 | 1796911590 | 1796911713 | 0.10 / 0.24 | 0.00 | 0.00 | none | ok |
| m5max-capacity-cost-pg/d2-head-e1-12070 | 1796911717 | 1796911847 | 0.34 / 3.07 | 0.00 | 0.01 | 88551 | other JVMs ran (pids 88551) |
| m5max-capacity-cost-pg/d3-head-e3-890 | 1796911852 | 1796911976 | 0.10 / 0.53 | 0.00 | 0.00 | 88551 | other JVMs ran (pids 88551) |
| m5max-capacity-cost-pg/d4-head-e3-2680 | 1796911981 | 1796912106 | 0.05 / 0.11 | 0.00 | 0.00 | 88551 | other JVMs ran (pids 88551) |
| m5max-capacity-cost-pg/d5-head-e1-large-2010 | 1796912110 | 1796912234 | 0.11 / 0.29 | 0.00 | 0.14 | 88551 | other JVMs ran (pids 88551) |
| m5max-capacity-cost-pg/d6-head-e1-large-6040 | 1796912239 | 1796912363 | 0.06 / 0.21 | 0.00 | 0.00 | 88551 | other JVMs ran (pids 88551) |
| m5max-capacity-cost-mongo/d1-head-e1-2770 | 1796912368 | 1796912484 | 0.23 / 0.85 | 0.00 | 0.00 | 88551 | other JVMs ran (pids 88551) |
| m5max-capacity-cost-mongo/d2-head-e1-8320 | 1796912488 | 1796912600 | 0.16 / 0.67 | 0.00 | 0.00 | 88551 | other JVMs ran (pids 88551) |
| m5max-capacity-cost-mongo/d3-head-e3-650 | 1796912605 | 1796912718 | 0.14 / 0.61 | 0.00 | 0.00 | 88551 | other JVMs ran (pids 88551) |
| m5max-capacity-cost-mongo/d4-head-e3-1950 | 1796912722 | 1796912834 | 0.07 / 0.16 | 0.00 | 0.00 | 88551 | other JVMs ran (pids 88551) |
| m5max-capacity-cost-mongo/d5-head-e1-large-1390 | 1796912839 | 1796912951 | 0.08 / 0.14 | 0.00 | 0.00 | 88551 | other JVMs ran (pids 88551) |
| m5max-capacity-cost-mongo/d6-head-e1-large-4160 | 1796912956 | 1796913069 | 0.07 / 0.18 | 0.00 | 0.00 | 88551 | other JVMs ran (pids 88551) |
| m5max-capacity-cost-mongo/d7-head-e2-1390 | 1796913074 | 1796913187 | 0.06 / 0.12 | 0.00 | 0.00 | 88551 | other JVMs ran (pids 88551) |
| m5max-capacity-cost-mongo/d8-head-e2-4160 | 1796913191 | 1796913303 | 0.05 / 0.14 | 0.00 | 0.00 | 88551 | other JVMs ran (pids 88551) |
| m5max-capacity-cost-mixed-pg/d1-head-mixed-4020 | 1796913308 | 1796913432 | 0.15 / 1.04 | 0.00 | 0.00 | 88551 | other JVMs ran (pids 88551) |
| m5max-capacity-cost-mixed-pg/d2-head-mixed-12070 | 1796913437 | 1796913561 | 0.07 / 0.18 | 0.00 | 0.00 | 88551 | other JVMs ran (pids 88551) |
| m5max-capacity-cost-mixed-mongo/d1-head-mixed-2770 | 1796913565 | 1796913677 | 0.31 / 1.10 | 0.00 | 0.00 | 88551 | other JVMs ran (pids 88551) |
| m5max-capacity-cost-mixed-mongo/d2-head-mixed-8320 | 1796913682 | 1796913793 | 0.09 / 0.43 | 0.00 | 0.01 | 88551 | other JVMs ran (pids 88551) |
| m5max-capacity-cost-pg-e2-trial/d1-head-e2-2010 | 1796913798 | 1796913920 | 0.13 / 0.72 | 0.00 | 0.00 | 88551 | other JVMs ran (pids 88551) |
| m5max-capacity-cost-pg-e2-trial/d2-head-e2-6040 | 1796913925 | 1796914048 | 0.07 / 0.19 | 0.00 | 0.01 | 88551 | other JVMs ran (pids 88551) |

20 measurements; void or disturbed: m5max-capacity-cost-pg/d2-head-e1-12070, m5max-capacity-cost-pg/d3-head-e3-890, m5max-capacity-cost-pg/d4-head-e3-2680, m5max-capacity-cost-pg/d5-head-e1-large-2010, m5max-capacity-cost-pg/d6-head-e1-large-6040, m5max-capacity-cost-mongo/d1-head-e1-2770, m5max-capacity-cost-mongo/d2-head-e1-8320, m5max-capacity-cost-mongo/d3-head-e3-650, m5max-capacity-cost-mongo/d4-head-e3-1950, m5max-capacity-cost-mongo/d5-head-e1-large-1390, m5max-capacity-cost-mongo/d6-head-e1-large-4160, m5max-capacity-cost-mongo/d7-head-e2-1390, m5max-capacity-cost-mongo/d8-head-e2-4160, m5max-capacity-cost-mixed-pg/d1-head-mixed-4020, m5max-capacity-cost-mixed-pg/d2-head-mixed-12070, m5max-capacity-cost-mixed-mongo/d1-head-mixed-2770, m5max-capacity-cost-mixed-mongo/d2-head-mixed-8320, m5max-capacity-cost-pg-e2-trial/d1-head-e2-2010, m5max-capacity-cost-pg-e2-trial/d2-head-e2-6040.
