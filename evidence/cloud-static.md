# Cloud validation evidence

Validated locally on December 11, 2026.

| Check | Observed result |
| --- | --- |
| Terraform 1.13.5 `init -backend=false`, `fmt -check`, and `validate` | EKS/VPC modules and locked providers loaded. Both capacity profiles use the same valid configuration. |
| Actionlint 1.7.9 | CI, publishing, and GitOps workflow definitions passed. |
| `bash -n` and Python AST validation | Cloud operations, evidence and admission scripts passed. |
| Helm 4.3.3 template rendering | AWS Load Balancer Controller 3.3.0, Argo Rollouts 2.43.12, Kyverno 3.8.2 and project observability rendered. Rollouts carried `--aws-verify-target-group`. |
| Workload manifest rendering | All six sandbox and production overlays rendered with fixture repositories, digests, and a certificate ARN. |
| Admission rendering and Kyverno CRD schema validation | Both environment fixtures passed. The sandbox repository appeared only in the sandbox digest policy. |
| GitOps fixture | Promotion changed one workload to its candidate digest. Stale reversion failed. Valid reversion restored the exact prior values. |
| ALB log fixture | The parser attributed three eligible order requests to two stable and one canary destinations. |
| Fault timing fixture | The report recovered 31 seconds to detection and 8 seconds from abort request to verified stable routing from the staged timestamps. |
| PITR comparison fixture | Identical source and restored samples passed. The comparison failed when a restored order was removed. |

The AWS operator must supply credentials, a state owner, a hosted zone, signed artifacts and an approved run budget before a real plan, apply or load event. Real admission outcomes, controller convergence, RDS RPO/RTO, and capacity ceilings require live measurements. Fixture values here represent script validation.
