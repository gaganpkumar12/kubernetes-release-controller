"""Configure workstation resources in an isolated GitOps checkout. Never edit release policy."""
from pathlib import Path
import re
import sys


def replace(text, key, value):
    updated, count = re.subn(r"(?m)^" + key + r": .*", f"{key}: {value}", text)
    if count != 1:
        raise ValueError(f"Expected one top-level {key}")
    return updated


def configure(folder):
    for app, pool, heap in (("orders", 6, 96), ("control-plane", 6, 112), ("fulfillment", 4, 88)):
        path = folder / (app + ".yaml")
        opts = (f"-XX:ActiveProcessorCount=2 -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Xms32m -Xmx{heap}m "
                "-Xss512k -XX:ReservedCodeCacheSize=48m -Dserver.tomcat.threads.max=36 "
                "-Dserver.tomcat.threads.min-spare=3 -Dspring.datasource.hikari.minimum-idle=2")
        if app == "fulfillment":
            opts += " -DWORKER_POLL_MS=35"
        text = replace(path.read_text(), "javaToolOptions", f'"{opts}"')
        text = re.sub(r'(?m)^( +)tag: stable$', r'\1tag: compact', text)
        text = re.sub(r'(?m)^jdbcPoolSize: .*\n', '', text)
        path.write_text(text + f"jdbcPoolSize: {pool}\n")


if __name__ == "__main__":
    configure(Path(sys.argv[1]))
