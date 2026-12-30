.PHONY: check lint test

SHELL := /usr/bin/env bash

check: lint test

lint:
	@set -euo pipefail; \
	if find . -name '*.java' -not -path './.gradle/*' | grep -q .; then \
		echo "Found unexpected .java files:"; \
		find . -name '*.java' -not -path './.gradle/*'; \
		exit 1; \
	fi; \
	if grep -rnE 'net\.(minecraft|fabricmc)' core/src/; then \
		echo "Forbidden Minecraft/Fabric import found in core/"; \
		exit 1; \
	fi

test:
	@set -euo pipefail; \
	./gradlew :core:test :fabric-26:build :fabric-26:compileGametestKotlin :fabric-1.21:build :fabric-1.21:compileGametestKotlin --no-daemon; \
	for jar in \
		fabric-26/build/libs/stitchmap-0.2.0+mc26.4.jar \
		fabric-1.21/build/libs/stitchmap-0.2.0+mc1.21.4.jar; do \
		test -f "$$jar"; \
		size=$$(stat -c%s "$$jar" 2>/dev/null || stat -f%z "$$jar"); \
		echo "$$jar: $$size bytes"; \
		test "$$size" -lt 614400; \
		if jar tf "$$jar" | grep -E '\.(so|dll|dylib)$$'; then \
			echo "Unexpected native library in $$jar"; \
			exit 1; \
		fi; \
	done
