# EKS release and rollback

This run provisions one AWS cell with independent RDS instances for order state and the release ledger. Start on your computer with the semantic failure demo, then the policy tests, then the pinned kind rollout. Start an AWS sandbox after those checkpoints.

The default `student` profile uses two private worker AZs, one NAT gateway, small nodes and two small single-AZ databases. It is sized for learning the release mechanics. The `qualification` profile uses three worker AZs and Multi-AZ databases, with one NAT gateway per AZ. Choose that profile for failover drills and set observed capacity before testing higher traffic. Use a separate sandbox AWS account and GitHub environment before deploying the production overlay.

## Prepare the account and plan

1. Choose the account, billing limit, region, cell CIDR, EKS bootstrap IAM role, hosted zone, and source repository. Reserve a nonoverlapping CIDR for every cell. Check public ALB addresses, VPC L-IP/ENI capacity, target-group count, EC2 limits, ECR storage, and RDS I/O headroom.
2. Copy `infra/terraform/sandbox.tfvars.example` to an operator-owned location. Obtain the account's GitHub OIDC provider ARN for `token.actions.githubusercontent.com` and the `sts.amazonaws.com` audience. Set `publish_repositories=true` for exactly one cell per environment/account.
3. Choose encrypted shared state and locking for team operation. This root defaults to local state, so a local trial needs a protected state directory and a single state owner. Make and review a saved plan before applying. The student plan still incurs EKS, EC2, NAT, database and storage charges. For a first AWS drill, provision a single student cell and record the full teardown.

```sh
terraform -chdir=infra/terraform init
terraform -chdir=infra/terraform validate
terraform -chdir=infra/terraform plan -var-file=/secure/cell.tfvars -out=/secure/cell.tfplan
terraform -chdir=infra/terraform show /secure/cell.tfplan
```

4. For the initial student sandbox only, run the optional offline check below. Review the resource changes, cost, deletion protection and teardown path separately before applying the exact plan in an authorized account.

~~~bash
set -o pipefail
terraform -chdir=infra/terraform show -json /secure/cell.tfplan | python3 scripts/sandbox_plan.py
~~~

The check expects one EKS cluster, one VPC, one NAT gateway and two private encrypted PostgreSQL databases with backups and deletion protection. It rejects replacement, updates, deletion, deferred changes and the other profiles. It reads the plan from stdin and prints aggregate counts and findings only. Keep plan files, state and raw JSON off Git. Passing does not establish AWS account access, cost or live deployment. Use the existing operator procedures for subsequent updates or teardown.

Only after approval of this exact plan, run the apply step.

```sh
terraform -chdir=infra/terraform apply /secure/cell.tfplan
```

The archived ALB controller IAM policy is the upstream v3.3.0 AWS policy. The Rollouts and business controller identity may only describe relevant AWS resources. The admission identity only pulls the release repositories. [AWS Load Balancer Controller installation](https://docs.aws.amazon.com/eks/latest/userguide/lbc-helm.html) · [Argo Rollouts ALB verification](https://argoproj.github.io/argo-rollouts/features/traffic-management/alb/)

## Bootstrap and publish

1. Set `AWS_ACCOUNT_ID`, `AWS_REGION`, `AWS_CLUSTER`, `KUBE_CONTEXT`, `ENVIRONMENT`, `ECR_REGISTRY`, `PUBLISH_WORKFLOW_REF` and `GRAFANA_PASSWORD_FILE`. Use an operator connected to the cluster's private management endpoint. Run `./scripts/aws-bootstrap.sh` before any workload sync. Configure your GitOps repository credentials in Argo CD.
2. Set a GitHub repository OIDC subject customization with these claim keys in this order.

```json
{"use_default":false,"include_claim_keys":["repo","environment","workflow_ref"]}
```

Configure the repository subject template with `PUT /repos/OWNER/REPO/actions/oidc/customization/sub`. Verify that the exact issued subject matches the IAM role condition before use. Protect the publishing and promotion environments with branch rules, reviewers, and least-privilege access. If the repository uses immutable subject IDs, update the Terraform subject conditions to match the issued subject including those IDs. [GitHub OIDC reference](https://docs.github.com/en/actions/reference/security/oidc)

3. In `release-publish-sandbox` and the separately protected production equivalent, set `AWS_ACCOUNT_ID`, `AWS_REGION`, `AWS_ECR_PUBLISHER_ROLE` and `ECR_REGISTRY`. Run **Publish signed release artifact** separately for orders, fulfillment, and control-plane. For the sandbox fault, publish `orders-fault`. The workflow verifies tests, signs the BuildKit digest, and signs its SBOM and provenance. Save the workflow artifact with the source SHA and registry reference.
4. In the matching `release-gitops-*` environment, set `AWS_ACCOUNT_ID`, `AWS_REGION`, `AWS_GITOPS_READ_ROLE`, `ECR_REGISTRY`, and `RELEASE_GITOPS_APP_ID`. Store the GitHub App private key as `RELEASE_GITOPS_APP_KEY`. Install that App on the source repository with Contents and Pull Requests write privileges. The App's repository-scoped tokens let PR checks run and avoid a long-lived push token. Require the CI checks and human review before merge.
5. Exercise admission with real signed stable and rollback references, isolated unsigned and wrong-identity fixtures, a tag, and an unavailable digest. Use `KUBE_CONTEXT`, `SIGNED_IMAGE`, `ROLLBACK_IMAGE`, `UNSIGNED_IMAGE`, `WRONG_SIGNER_IMAGE`, `MUTABLE_IMAGE`, and `UNAVAILABLE_IMAGE` with `make test-admission`. Prepare negative image fixtures using separately authorized ECR fixture credentials in the sandbox, and omit every unsigned fixture from GitOps. See the test output for the rejecting policy. Exercise complete upstream registry loss independently against a previously unseen signed digest in an isolated copy of this admission setup, then repeat after restoring access. Keep that result separate from the unavailable-image test. [Kyverno image policies](https://release-1-18-0.kyverno.io/docs/policy-types/image-validating-policy/)

## Bootstrap the stable revision

1. Provision migration ownership and restricted logins for orders and fulfillment in the data database, plus a dedicated control service role in the separate audit database. Use the RDS CA bundle and TLS hostname verification. Run the orders Flyway migration from a VPC runner with the signed stable orders image in the `migrate` profile, then execute `scripts/data-grants.sql` as the migration owner. Use separate Kubernetes secrets named `release-orders-db`, `release-fulfillment-db`, `release-data-migrate-db`, and `release-control-db`. Each has `url`, `username`, and `password` keys. When using the optional Argo CD PreSync Job, configure `migration.image` to the separately signed migration-capable digest. Use a connection string with working certificate trust in the image or commit a mounted CA bundle to your platform configuration.
2. Provision `release-auth` from the credential store. Its `probe-token`, `release-token`, `gate-token`, and `operator-token` are independent values. Provision an orders repair token only when running the incident drill. Keep release/repair access private. Use separate database auditor credentials for read-only proof.
3. Populate `gitops/envs/<environment>/{orders,fulfillment,control-plane}.yaml` with the pinned signed ECR images, cell ID, ALB certificate ARN and access log configuration. Use the signed control-plane image for the gate Job on each application. Add the ALB access log bucket output and set the prefix to `release`. Supply the public order hostname and choose the exposure scheme approved for the load generators. Keep fulfillment and probe services internal.
4. Install the AppProject and Applications and leave automatic sync disabled during qualification. Sync control-plane, then fulfillment, then orders at the reviewed initial Git commit. Verify RDS sessions, endpoint readiness and both ALB TargetGroupBindings before accepting test traffic. For public DNS, create a Route 53 alias to the Ingress load balancer matching `orders_host`. Workload ALBs bootstrap after Terraform certificate validation.
5. Check Pod IP availability, standby replicas, and admission. Forward the private API for the authorized runner and confirm Grafana shows fresh order and fulfillment series.

```sh
helm --kube-context "$KUBE_CONTEXT" upgrade --install release-gitops deploy/charts/gitops \
  -n argocd --set repository="$GITOPS_REPO_URL",environment="$ENVIRONMENT",routingMode=alb \
  --set applicationPrefix="$ENVIRONMENT-$CELL_ID",autoSync=false
kubectl --context "$KUBE_CONTEXT" -n release-system port-forward svc/control-plane 8080:8080
```

## Run order release and fault evidence

For each trial, dispatch **Propose digest promotion or rollback** with mode `promote`, the signed digest, a new release UUID, and the previous stable GitOps commit observed by Argo CD. Merge the reviewed PR. Export `RELEASE_ID`, `GITOPS_SHA` (the actual merged commit), `PREVIOUS_GITOPS_SHA`, `PREVIOUS_DIGEST`, and `CANDIDATE_DIGEST` from the approved proposal. Set `CELL_ID`, `CONTROL_URL`, `RELEASE_TOKEN`, `ORDERS_URL`, and `ORDER_PROOF_DSN` for the sandbox runner. The workflow records a separate release UUID because the merge commit cannot contain its own hash. The control plane compares the registered exact SHA with observed Argo CD sync state.

- Run `make smoke-aws` with a healthy candidate. It registers intent, initiates the exact sync, sends scheduled load, and records desired and ALB-observed weights, target health, analysis results and release audit. It requires every gate to pass at 5%, 25%, and 100%. Compare each target group's readiness and weight history around the transitions.
- Run `make demo-aws-fault` with the signed sandbox-only faulty orders digest. It expects a business completion failure at 5%, detects stable routing from the ALB API, independently lists affected live orders from RDS, and emits detection and rollback timing. Retain the state if a timing threshold fails.
- To quantify actual distribution, download the cell's test access logs from the configured S3 prefix after their delivery delay. For each stage, pass its observed start/end and the two target-group ARNs from the timeline to `scripts/aws-access-log-distribution.py`. This counts recorded ALB POSTs by true destination. Pair the results with observed target weights, pod warm-up and deregistration times.
- Run `./scripts/aws-rollout.sh low-samples` with a healthy candidate and low offered HTTP traffic. Separately stop business probe data or Prometheus access, and run tests with the stable/canary readiness withdrawn in separate trials. Capture WAIT reasons, continue past ten continuous minutes of unavailable or insufficient evidence, and preserve the AnalysisRun result. Re-enable signals before subsequent tests.

For a runtime abort, wait until the ALB forwards all requests to healthy stable targets. Dispatch the GitOps workflow with mode `revert`, the same failed UUID and the recorded rollback digest. It refuses to revert an overlay which has already moved to a different release. After merge, set `GITOPS_SHA` to the revert commit and set `OPERATOR_TOKEN`. Run `./scripts/aws-rollout.sh converge`, then force a repeat sync of the same revision while repeating the ALB observation. Keep both audit records and the post-sync ALB measurements.

Keep generating stable requests long enough to observe three fresh, adequate healthy evidence windows. Use the affected order CSV to drive the authorized, idempotent repair endpoint after the canary has stopped receiving live traffic. Reconcile original accepted IDs and repaired artifact IDs independently. Record repair disposition and its elapsed time separately from route restoration. Remove any incident-only service creds after the drill.
