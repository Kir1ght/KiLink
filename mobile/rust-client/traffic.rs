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

#[derive(Debug)]
pub struct Rules {
    block: Group,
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
        ensure!(
            request.block.len() + request.proxy.len() + request.direct.len() <= 1024,
            "too many traffic rules"
        );
        let mut direct = Group::compile(&request.direct)?;
        if request.lan {
            direct.ips.extend(parse_ip_rules(
                "10.0.0.0/8 172.16.0.0/12 192.168.0.0/16 169.254.0.0/16",
            ));
        }
        Ok(Self {
            block: Group::compile(&request.block)?,
            proxy: Group::compile(&request.proxy)?,
            direct,
            default: if request.global {
                Path::Proxy
            } else {
                Path::Direct
            },
        })
    }

    pub fn blocks_ip(&self, ip: &IpAddr) -> bool {
        self.block.matches(ip, None)
    }

    pub fn route(&self, ip: &IpAddr, domain: Option<&str>) -> Path {
        let host = domain.map(|name| name.trim_end_matches('.').to_ascii_lowercase());
        if self.block.matches(ip, host.as_deref()) {
            Path::Block
        } else if self.proxy.matches(ip, host.as_deref()) {
            Path::Proxy
        } else if self.direct.matches(ip, host.as_deref()) {
            Path::Direct
        } else {
            self.default
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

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
        let r = Rules::parse(text).unwrap();
        let ip = "192.0.2.2".parse().unwrap();
        assert_eq!(r.route(&ip, None), Path::Direct);
        assert_eq!(r.route(&ip, Some("api.vk.com")), Path::Proxy);
        assert!(Rules::parse(&text.replace("domain:vk.com", "geosite:unknown")).is_err());
    }
}
