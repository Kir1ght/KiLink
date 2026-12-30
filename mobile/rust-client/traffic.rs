//! Local profile for IPv4 packets. No domain, credential or address logging.
use crate::sni::{IpRule, parse_ip_rules};
use anyhow::{Result, bail, ensure};
use serde::Deserialize;
use std::collections::HashSet;
use std::net::IpAddr;
use std::sync::Arc;

#[derive(Debug, PartialEq, Eq, Clone, Copy)]
pub enum Path {
    Block,
    Proxy,
    Direct,
}

#[derive(Deserialize)]
struct Profile {
    global: bool,
    lan: bool,
    #[serde(default)]
    overlay: bool,
    proxy: Vec<String>,
    direct: Vec<String>,
    block: Vec<String>,
}

#[derive(Default, Debug)]
struct Group {
    suffix: HashSet<String>,
    full: HashSet<String>,
    patterns: Vec<regex::Regex>,
    ips: Vec<IpRule>,
    ru_ranges: Vec<(u32, u32)>,
}

impl Group {
    fn add(&mut self, rule: &str, user: bool) -> Result<()> {
        let Some((kind, body)) = rule.split_once(':') else {
            bail!("invalid traffic rule")
        };
        ensure!(
            !body.is_empty() && body.len() <= 253 && body.is_ascii(),
            "invalid traffic value"
        );
        match kind {
            "domain" => {
                self.suffix.insert(body.into());
            }
            "full" => {
                self.full.insert(body.into());
            }
            "regexp" => self.patterns.push(
                regex::Regex::new(body).map_err(|_| anyhow::anyhow!("invalid traffic regexp"))?,
            ),
            "ip" => {
                let ips = parse_ip_rules(body);
                ensure!(ips.len() == 1, "invalid traffic prefix");
                self.ips.extend(ips);
            }
            "geoip" if user && body == "ru" && self.ru_ranges.is_empty() => {
                // VK transports IPv4 only. Validate the sorted, disjoint asset once per session.
                for cidr in include_str!("../app/src/main/assets/geosite/geoip-ru.txt").lines() {
                    if cidr.contains(':') {
                        continue;
                    }
                    let (ip, bits) = cidr.split_once('/').ok_or_else(|| anyhow::anyhow!("invalid RU network"))?;
                    let start = u32::from(ip.parse::<std::net::Ipv4Addr>()?);
                    let bits = bits.parse::<u32>()?;
                    ensure!((1..=32).contains(&bits), "invalid RU prefix");
                    let mask = !(u32::MAX << (32 - bits));
                    ensure!(start & mask == 0 && self.ru_ranges.last().is_none_or(|&(_, end)| end < start),
                        "unordered RU networks");
                    self.ru_ranges.push((start, start | mask));
                }
                ensure!(!self.ru_ranges.is_empty(), "empty RU network list");
            }
            "geosite" if user => {
                let data = match body {
                    "category-ru" => include_str!("../app/src/main/assets/geosite/category-ru.txt"),
                    "category-ads-all" => {
                        include_str!("../app/src/main/assets/geosite/category-ads-all.txt")
                    }
                    "private" => include_str!("../app/src/main/assets/geosite/private.txt"),
                    _ => bail!("unsupported traffic category"),
                };
                for entry in data.lines() {
                    self.add(entry, false)?;
                }
            }
            _ => bail!("unsupported traffic rule"),
        }
        Ok(())
    }

    fn compile(rules: &[String]) -> Result<Self> {
        let mut group = Self::default();
        for entry in rules {
            group.add(entry, true)?;
        }
        Ok(group)
    }

    fn matches(&self, ip: &IpAddr, domain: Option<&str>) -> bool {
        if let IpAddr::V4(addr) = ip {
            let n = u32::from(*addr);
            let index = self.ru_ranges.partition_point(|&(_, last)| last < n);
            if self.ru_ranges.get(index).is_some_and(|&(first, _)| first <= n) {
                return true;
            }
        }
        if self.ips.iter().any(|rule| rule.matches(ip)) {
            return true;
        }
        let Some(host) = domain else {
            return false;
        };
        if self.full.contains(host) {
            return true;
        }
        let mut part = host;
        loop {
            if self.suffix.contains(part) {
                return true;
            }
            let Some((_, rest)) = part.split_once('.') else {
                break;
            };
            part = rest;
        }
        self.patterns.iter().any(|pattern| pattern.is_match(host))
    }
}

pub fn force_vpn(host: &str) -> bool {
    let name = host.trim_end_matches('.').to_ascii_lowercase();
    let data = include_str!("../app/src/main/assets/geosite/force-vpn-domains.txt");
    data.lines().any(|entry| {
        let suffix = entry.trim_start_matches("domain:");
        name == suffix || name.strip_suffix(suffix).is_some_and(|p| p.ends_with('.'))
    })
}

#[derive(Debug)]
pub struct Rules {
    force_vpn: Group,
    pub overlay: bool,
    block: Group,
    preset_block: Group,
    preset_direct: Group,
    proxy: Group,
    direct: Group,
    default: Path,
}

impl Rules {
    pub fn local() -> Result<Option<Arc<Self>>> {
        let Some(json) = std::env::var_os("KILINK_TRAFFIC") else {
            return Ok(None);
        };
        Ok(Some(Arc::new(Self::parse(&json.to_string_lossy())?)))
    }

    pub fn parse(json: &str) -> Result<Self> {
        ensure!(json.len() <= 49152, "traffic profile too large");
        let request: Profile = serde_json::from_str(json)?;
        ensure!(request.global, "unrestricted direct fallback is disabled");
        ensure!(
            request.block.len() + request.proxy.len() + request.direct.len() <= 1024,
            "too many traffic rules"
        );
        let (preset_block, block): (Vec<_>, Vec<_>) = request.block.into_iter()
            .partition(|s| s.starts_with("geosite:"));
        let (sets, custom): (Vec<_>, Vec<_>) = request.direct.into_iter()
            .partition(|s| s.starts_with("geosite:") || s.starts_with("geoip:"));
        let mut force_vpn = Group::default();
        if sets.iter().any(|e| e == "geosite:category-ru" || e == "geoip:ru") {
            for entry in include_str!("../app/src/main/assets/geosite/force-vpn-domains.txt").lines() {
                force_vpn.add(entry, false)?;
            }
            ensure!(!force_vpn.suffix.is_empty(), "missing Force VPN rules");
        }
        let mut preset_direct = Group::compile(&sets)?;
        let direct = Group::compile(&custom)?;
        if request.lan {
            preset_direct.ips.extend(parse_ip_rules(
                "10.0.0.0/8 172.16.0.0/12 192.168.0.0/16 169.254.0.0/16",
            ));
        }
        Ok(Self {
            force_vpn,
            overlay: request.overlay,
            block: Group::compile(&block)?,
            preset_block: Group::compile(&preset_block)?,
            preset_direct,
            proxy: Group::compile(&request.proxy)?,
            direct,
            default: Path::Proxy,
        })
    }

    pub fn blocks_ip(&self, ip: &IpAddr) -> bool {
        self.block.matches(ip, None)
    }

    pub fn route(&self, ip: &IpAddr, domain: Option<&str>) -> Path {
        self.explicit(ip, domain).unwrap_or(self.default)
    }

    pub fn explicit(&self, ip: &IpAddr, domain: Option<&str>) -> Option<Path> {
        let host = domain.map(|name| name.trim_end_matches('.').to_ascii_lowercase());
        Some(if self.block.matches(ip, host.as_deref()) {
            Path::Block
        } else if self.proxy.matches(ip, host.as_deref()) {
            Path::Proxy
        } else if self.direct.matches(ip, host.as_deref()) {
            Path::Direct
        } else if self.force_vpn.matches(ip, host.as_deref()) {
            Path::Proxy
        } else if self.preset_block.matches(ip, host.as_deref()) {
            Path::Block
        } else if self.preset_direct.matches(ip, host.as_deref()) {
            Path::Direct
        } else {
            return None;
        })
    }

    pub fn decision(&self, ip: &IpAddr, domain: Option<&str>) -> Option<Path> {
        if self.overlay { self.explicit(ip, domain) } else { Some(self.route(ip, domain)) }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn manual_actions_precede_builtin_sets_and_overlay_can_fall_through() {
        let rules = Rules::parse(r#"{"global":true,"lan":true,"overlay":true,
            "block":["geosite:category-ads-all","domain:deny.ru"],
            "proxy":["domain:deny.ru","domain:adfox.ru"],
            "direct":["domain:adfox.ru","domain:a.mts.ru","geosite:category-ru"]}"#).unwrap();
        let ip = "192.0.2.1".parse().unwrap();
        for (domain, expected) in [
            ("deny.ru", Some(Path::Block)), ("adfox.ru", Some(Path::Proxy)),
            ("api.a.mts.ru", Some(Path::Direct)), ("mc.yandex.ru", Some(Path::Block)),
            ("other.ru", Some(Path::Direct)), ("other.org", None),
        ] {
            assert_eq!(rules.decision(&ip, Some(domain)), expected, "{domain}");
        }
    }

    #[test]
    fn ru_allocations_obey_exceptions_and_boundaries() {
        let rules = Rules::parse(r#"{"global":true,"lan":true,"proxy_dns":true,"proxy":["domain:private.ru","ip:2.56.24.2"],"direct":["domain:private.ru","ip:2.56.24.2","geosite:category-ru","geoip:ru"],"block":[]}"#).unwrap();
        let route = |ip: &str, host| rules.route(&ip.parse().unwrap(), host);
        assert_eq!(route("2.56.23.255", None), Path::Proxy);
        assert_eq!(route("2.56.24.0", None), Path::Direct);
        assert_eq!(route("2.56.27.255", Some("foreign.example")), Path::Direct);
        assert_eq!(route("2.56.24.1", Some("api.private.ru")), Path::Proxy);
        assert_eq!(route("2.56.24.2", Some("vk.com")), Path::Proxy);
        assert_eq!(route("203.0.113.1", None), Path::Proxy);
    }

    #[test]
    fn categories_and_precedence_match_android() {
        let r = Rules::parse(r#"{"global":true,"lan":true,"proxy":["domain:example.ru","ip:10.2.0.0/16"],"direct":["geosite:category-ru","geosite:private","regexp:.*\\.su$"],"block":["geosite:category-ads-all","full:stats.example.ru","ip:10.2.0.2"]}"#).unwrap();
        let ip = "203.0.113.5".parse().unwrap();
        for host in [
            "AVITO.st.",
            "m.vk.com",
            "shop.ru",
            "site.su",
            "xn--80a.xn--p1ai",
            "printer.lan",
        ] {
            assert_eq!(r.route(&ip, Some(host)), Path::Direct, "{host}");
        }
        for host in [
            "notvk.com",
            "ru.example.net",
            "evil.su.example.org",
            "m.example.ru",
            "sub.stats.example.ru",
        ] {
            assert_eq!(r.route(&ip, Some(host)), Path::Proxy, "{host}");
        }
        for host in ["mc.yandex.ru", "ad.doubleclick.net", "stats.example.ru"] {
            assert_eq!(r.route(&ip, Some(host)), Path::Block, "{host}");
        }
        assert_eq!(r.route(&"10.1.1.1".parse().unwrap(), None), Path::Direct);
        assert_eq!(r.route(&"10.2.0.1".parse().unwrap(), None), Path::Proxy);
        assert_eq!(r.route(&"10.2.0.2".parse().unwrap(), None), Path::Block);
    }

    #[test]
    fn direct_default_and_unknown_rule_rejected() {
        let text =
            r#"{"global":false,"lan":false,"proxy":["domain:vk.com"],"direct":[],"block":[]}"#;
        assert!(Rules::parse(text).is_err());
        assert!(Rules::parse(&text.replace("domain:vk.com", "geosite:unknown")).is_err());
    }
}
