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
            || official_release.port().is_some()
            || !official_release.username().is_empty()
            || official_release.password().is_some()
            || official_release.query().is_some()
            || official_release.fragment().is_some()
            || !official_file(official_release)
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

fn official_file(url: &Url) -> bool {
    let prefixes: &[&str] = match url.host_str() {
        Some("github.com") => &[
            "/N3urda/hongguoTV/releases/download/",
            "/N3urda/hongguoTV/releases/latest/download/",
        ],
        Some("raw.githubusercontent.com") => &["/N3urda/hongguoTV/"],
        _ => return false,
    };
    prefixes.iter().any(|prefix| {
        url.path().strip_prefix(prefix).is_some_and(|path| {
            !path.is_empty()
                && (url.host_str() != Some("raw.githubusercontent.com")
                    || (path.contains('/') && path.ends_with(".hgp")))
        })
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn signed_provider_files_follow_selected_download_route() {
        let url = Url::parse(
            "https://raw.githubusercontent.com/N3urda/hongguoTV/provider-updates/stable.hgp",
        )
        .unwrap();
        assert_eq!(UpdateRoute::Automatic.urls(&url).len(), 3);
        assert_eq!(UpdateRoute::Github.urls(&url), vec![url.clone()]);
        assert_eq!(
            UpdateRoute::Ghfast.urls(&url)[0].as_str(),
            format!("https://ghfast.top/{url}")
        );
        for bad in [
            "https://raw.githubusercontent.com/other/repo/main/stable.hgp",
            "https://raw.githubusercontent.com/N3urda/hongguoTV/main/file.txt",
            "https://raw.githubusercontent.com/N3urda/hongguoTV/main/stable.hgp?x=1",
        ] {
            assert!(
                UpdateRoute::Automatic
                    .urls(&Url::parse(bad).unwrap())
                    .is_empty()
            );
        }
    }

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
