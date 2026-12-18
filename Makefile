# xslt-tools: build, test and install locally.
PREFIX  ?= $(HOME)/.local
DATADIR ?= $(PREFIX)/share/xslt-tools

.PHONY: all jar test install uninstall clean

all: jar

jar:
	mvn -q -DskipTests package

test:
	mvn -q verify

# jar → ~/.local/share/xslt-tools/xslt-tools.jar, launcher → ~/.local/bin/xslt
install: jar
	install -d $(DATADIR) $(PREFIX)/bin
	install -m 644 target/xslt-tools-*-all.jar $(DATADIR)/xslt-tools.jar
	install -m 755 bin/xslt $(PREFIX)/bin/xslt
	@echo "installed $(DATADIR)/xslt-tools.jar and $(PREFIX)/bin/xslt"

uninstall:
	rm -rf $(DATADIR) $(PREFIX)/bin/xslt

clean:
	mvn -q clean
