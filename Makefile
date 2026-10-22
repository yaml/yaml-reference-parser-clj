R := https://github.com/makeplus/makes
M := .cache/makes
$(shell [ -d '$M' ] || git clone -q $R '$M')
YAMLSCRIPT-VERSION := 0.2.24
include $M/init.mk
include $M/babashka.mk
include $M/clojure.mk
include $M/lein.mk
include $M/yamlscript.mk
include $M/perl.mk
include $M/clean.mk
include $M/shell.mk

# Clojars credentials for 'make release' come from the environment or
# from the clojure user and token keys in this file:
REAL-HOME := $(HOME)
PUBLISH-SECRETS := $(REAL-HOME)/.publish-secrets
CLOJARS-USER = $${CLOJARS_USERNAME:-$$($(YS) -e '.clojure.user:say' \
  $(PUBLISH-SECRETS) 2>/dev/null || true)}
CLOJARS-TOKEN = $${CLOJARS_PASSWORD:-$$($(YS) -e '.clojure.token:say' \
  $(PUBLISH-SECRETS) 2>/dev/null || true)}

export HOME := $(LOCAL-HOME)

TEST-SUITE := test/suite

YAML-GRAMMAR-CLJ := src/yaml_parser/grammar.cljc
YAML-GRAMMAR-YAML := share/yaml-spec-1.2-patched.yaml

MAKES-CLEAN := \
  target \
  .cpcache \

MAKES-REALCLEAN := \
  $(TEST-SUITE) \


grammar: $(YAML-GRAMMAR-CLJ) src/yaml_parser/canonical.cljc

$(YAML-GRAMMAR-CLJ): $(YAML-GRAMMAR-YAML) util/generate-yaml-grammar $(YS)
	util/generate-yaml-grammar \
	  --from $< \
	  --namespace yaml-parser > $@

src/yaml_parser/canonical.cljc: $(YAML-GRAMMAR-YAML) util/generate-yaml-grammar $(YS)
	util/generate-yaml-grammar --from $< --namespace yaml-parser \
	  --canonical > $@

test: unit-test suite-test

unit-test: $(BB) grammar
	$(BB) -cp src:test -m yaml-parser.core-test

suite-test: $(BB) $(PERL) grammar $(TEST-SUITE)
	BABASHKA_CLASSPATH=src:test prove -v test/*.t

test-overrides: $(BB) $(PERL) grammar $(TEST-SUITE)
	YAML_PARSER_TEST_OVERRIDES=1 BABASHKA_CLASSPATH=src:test \
	  prove -v test/*.t

$(TEST-SUITE):
	mkdir -p $@
	git -C $@ init --quiet
	git -C $@ remote add origin https://github.com/yaml/yaml-test-suite
	git -C $@ fetch origin main
	git -C $@ reset --hard FETCH_HEAD

jar: $(PERL) $(CLOJURE)
	$(CLOJURE) -T:build jar

deploy: $(PERL) $(CLOJURE)
	$(CLOJURE) -T:build deploy

release: $(PERL) $(CLOJURE) $(YS)
	@[ -n "$(VERSION)" ] || { echo "usage: make release VERSION=x.y.z"; exit 1; }
	@git diff --quiet && git diff --cached --quiet || \
	  { echo "git tree not clean"; exit 1; }
	@[ -n "$(CLOJARS-USER)" ] && [ -n "$(CLOJARS-TOKEN)" ] || { \
	  echo "Set CLOJARS_USERNAME and CLOJARS_PASSWORD" \
	    "or clojure.user and clojure.token in $(PUBLISH-SECRETS)"; \
	  exit 1; \
	}
	$(MAKE) test
	CLOJARS_USERNAME="$(CLOJARS-USER)" CLOJARS_PASSWORD="$(CLOJARS-TOKEN)" \
	  $(CLOJURE) -T:build deploy
	HOME=$(REAL-HOME) git tag -a v$(VERSION) -m "Release v$(VERSION)"
	HOME=$(REAL-HOME) git push origin HEAD:main v$(VERSION)
	@echo "Released $(VERSION) to Clojars and pushed main and v$(VERSION)"

deploy-lein: $(PERL) $(LEIN)
	$(LEIN) deploy clojars
