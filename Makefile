SHELL := /usr/bin/env bash
.DEFAULT_GOAL := help
RATE ?= 15
SECONDS_PER_RUN ?= 30
BENCH_TARGETS ?= 128
CELL_BENCH_OUT ?= evidence/local/cell
WORKER_POLL_MS ?= 50

.PHONY: test-wave-fencing
.PHONY: help up down test test-data test-compat test-policy test-telemetry   demo-good demo-silent-failure test-rollout-kind kind-down demo-low-samples   test-admission smoke-aws demo-aws-fault demo-aws-low-samples drill-recovery drill-aws-recovery   bench bench-cell bench-control bench-fleet verify-bundle

help:
	@printf '%s\n' \
	  'Local PostgreSQL and Spring Boot' \
	  '  make demo-good demo-silent-failure       prove acceptance versus completion' \
	  '  make test test-compat                    test data, worker, policy and compatibility' \
	  '  make up / make down                      start or stop the Docker Compose stack' \
	  '  make bench-cell RATE=15                 measure independent durable completions' \
	  '  make bench-control BENCH_TARGETS=128     measure ledger and policy transactions' \
	  '  make drill-recovery                      restore order and audit DBs from archived WAL' \
	  'Local Kubernetes' \
	  '  make test-rollout-kind                   exercise bad and good rollouts' \
	  '  make demo-low-samples                    hold then abort at the pinned Job deadline' \
	  '  make kind-down                           delete the local experiment cluster' \
	  'AWS and verification' \
	  '  make test-admission smoke-aws demo-aws-fault drill-aws-recovery' \
	  '  make bench-fleet FLEET_ARGS="..."         qualify independent per-cell goodput' \
	  '  make verify-bundle                       verify builds, the native tests and syntax'

up:
	./scripts/compose-local.sh up -d --build

down:
	./scripts/compose-local.sh down

test: test-policy test-data test-wave-fencing

test-policy:
	./scripts/control-local.sh

test-telemetry:
	mvn -B -pl control-plane -Dtest=EvidenceAdapterTest test

test-data:
	./scripts/data-local.sh test

test-compat:
	./scripts/data-local.sh test-compat

demo-good:
	./scripts/data-local.sh demo-good

demo-silent-failure:
	./scripts/data-local.sh demo-silent-failure

test-rollout-kind:
	./scripts/kind-test.sh bad
	./scripts/kind-test.sh good

demo-low-samples:
	./scripts/kind-test.sh held

kind-down:
	./scripts/kind-down.sh

test-admission:
	./scripts/admission-test.sh

smoke-aws:
	./scripts/aws-rollout.sh good

demo-aws-fault:
	./scripts/aws-rollout.sh fault

demo-aws-low-samples:
	./scripts/aws-rollout.sh low-samples

drill-recovery:
	python3 scripts/recovery-local.py

drill-aws-recovery:
	./scripts/aws-recovery.sh

bench: bench-cell bench-control

bench-cell:
	python3 bench/local-cell.py --rate $(RATE) --seconds $(SECONDS_PER_RUN) \
	  --worker-poll-ms $(WORKER_POLL_MS) --output "$(CELL_BENCH_OUT)"

bench-control:
	BENCH_TARGETS=$(BENCH_TARGETS) ./scripts/control-local.sh

test-wave-fencing:
	@python3 bench/test-wave-fencing.py

bench-fleet:
	python3 bench/qualify.py $(FLEET_ARGS)

verify-bundle:
	./scripts/verify-source.sh
	$(MAKE) test test-compat drill-recovery
