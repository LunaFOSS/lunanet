#!/usr/bin/env python3
"""Build the offline name index from a pinned AdGuard CompaniesDB checkout."""

import argparse
import hashlib
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
REVISION = "72a4aef9f035fe9edf17b1dc310aa439a6f202f6"
CATALOG = ROOT / "engine/domain_catalog.tsv"
LICENSE = ROOT / "app/src/main/assets/licenses/companiesdb.txt"


def read(path, digest):
    data = path.read_bytes()
    if hashlib.sha256(data).hexdigest() != digest:
        raise ValueError(f"Unexpected {path.name}, use CompaniesDB {REVISION}")
    return data


def label(name):
    return " ".join(re.sub(r"[\x00-\x1f]", " ", name).split())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("checkout", type=Path)
    parser.add_argument("sitemap", type=Path, help="Local copy of the WhoTracks.Me sitemap.json")
    args = parser.parse_args()
    folder = args.checkout
    # Only enable a deep link if both the host and tracker page agree.
    pages = {(row["name"], row["url"]) for row in json.loads(args.sitemap.read_bytes())["tracker"]}
    aliases = {"doubleclick.net": "doubleclick", "cloudflareinsights.com": "cloudflare_insights"}
    data = json.loads(read(folder / "dist/trackers.json",
                           "d9c5237d8f2b56e72686994948f30355d6e4f69dfed6a1bd6144f9686a68c049"))
    companies = json.loads(read(folder / "dist/companies.json",
                                "ae59002a7280727db7b4176d823ec186317a23f4ab6e309ac828ee0833e26732"))["companies"]
    license_text = read(folder / "LICENSE", "187442db4df3afd21f2f0525739fd4beac28a62daaba3ee8d3533f60e7c33ec7")
    records = []
    for domain, service_id in sorted(data["trackerDomains"].items()):
        service = data["trackers"][service_id]
        category = data["categories"][str(service["categoryId"])]
        company_id = service["companyId"] or ""
        company = companies[company_id]["name"] if company_id else ""
        # The two eBay identifiers represent different groups of domains.
        if company_id == "ebay_partner_network":
            company = "eBay Partner Network"
        page = aliases.get(domain, service_id)
        if (domain, f"/trackers/{page}.html") not in pages or not re.fullmatch(r"[a-zA-Z0-9_-][a-zA-Z0-9._-]*", page):
            page = "-"
        fields = [domain, category, company_id, label(company), label(service["name"]), page]
        if not re.fullmatch(r"[a-z0-9.-]+", domain) or any(re.search(r"[\x00-\x1f]", x) for x in fields):
            raise ValueError(f"Invalid entry for {domain}")
        records.append("\t".join(fields))
    CATALOG.write_text("\n".join(records) + "\n", encoding="utf-8")
    LICENSE.write_bytes(license_text)


if __name__ == "__main__":
    main()
