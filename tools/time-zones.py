"""Generate time-zone metadata from public domain IANA tzdata.zi and zone.tab."""

import sys
from pathlib import Path


def generate(directory):
    primary = {
        line.split()[2]
        for line in (directory / "zone.tab").read_text().splitlines()
        if line and not line.startswith("#")
    }
    data = (directory / "tzdata.zi").read_text().splitlines()
    names = {}
    for line in data:
        if line.startswith("Z "):
            name = line.split()[1]
            if name != "Factory":
                names[name] = name
        elif line.startswith("L "):
            _, target, name, *_ = line.split()
            names[name] = name if name in primary else target

    # Preserve same-territory links flattened to a different country by zic.
    names.update({
        "Africa/Asmera": "Africa/Asmara",
        "Africa/Timbuktu": "Africa/Bamako",
        "America/Coral_Harbour": "America/Atikokan",
        "America/Virgin": "America/St_Thomas",
        "Antarctica/South_Pole": "Antarctica/McMurdo",
        "Iceland": "Atlantic/Reykjavik",
        "Atlantic/Jan_Mayen": "Arctic/Longyearbyen",
        "Pacific/Truk": "Pacific/Chuuk",
        "Pacific/Yap": "Pacific/Chuuk",
        "Pacific/Ponape": "Pacific/Pohnpei",
    })
    print("# IANA tzdb", data[0].split()[-1], "- public domain")
    for name, target in sorted(names.items()):
        if target in {"Etc/UTC", "Etc/GMT"}:
            target = "UTC"
        print(name if name == target else name + " " + target)


if __name__ == "__main__":
    generate(Path(sys.argv[1]))
