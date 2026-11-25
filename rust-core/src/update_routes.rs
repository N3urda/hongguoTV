// SPDX-License-Identifier: GPL-3.0-only
use serde::{Deserialize, Serialize};
use url::Url;

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum UpdateRoute {
    #[default]
    Automatic,
    Github,
    Ghfast,
    GhProxy,
}

impl UpdateRoute {
    pub fn urls(self, official_release: &Url) -> Vec<Url> {
        if official_release.scheme() != "https"
            || official_release.host_str() != Some("github.com")
            || official_release.port().is_some()
            || !official_release.username().is_empty()
            || official_release.password().is_some()
            || official_release.query().is_some()
            || official_release.fragment().is_some()
            || ![
                "/N3urda/hongguoTV/releases/download/",
                "/N3urda/hongguoTV/releases/latest/download/",
            ]
            .iter()
            .any(|prefix| {
                official_release
                    .path()
                    .strip_prefix(prefix)
                    .is_some_and(|asset| !asset.is_empty())
            })
        {
            return Vec::new();
        }
        let mirror = |host| Url::parse(&format!("https://{host}/{official_release}")).unwrap();
        match self {
            Self::Automatic => vec![
                official_release.clone(),
                mirror("ghfast.top"),
                mirror("gh-proxy.org"),
            ],
            Self::Github => vec![official_release.clone()],
            Self::Ghfast => vec![mirror("ghfast.top")],
            Self::GhProxy => vec![mirror("gh-proxy.org")],
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn routes_only_this_projects_release_files_in_the_selected_order() {
        let direct =
            Url::parse("https://github.com/N3urda/hongguoTV/releases/download/rust-v0.5.0/app.zip")
                .unwrap();
        let automatic = UpdateRoute::Automatic.urls(&direct);
        assert_eq!(automatic[0], direct);
        assert_eq!(automatic[1].host_str(), Some("ghfast.top"));
        assert_eq!(automatic[2].host_str(), Some("gh-proxy.org"));
        assert_eq!(UpdateRoute::GhProxy.urls(&direct), [automatic[2].clone()]);
        let other = Url::parse("https://github.com/other/repo/releases/download/v1/a.zip").unwrap();
        assert!(UpdateRoute::Automatic.urls(&other).is_empty());
    }
}
