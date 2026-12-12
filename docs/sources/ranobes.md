# Ranobes

- Ask before any check against the live site. It locks a device out for about an hour after reading too fast.
- The site sits behind DDoS-Guard, not Cloudflare. Its own image captcha is what the browser verification answers.
- `ranobes.top` is the former address, now behind Cloudflare. Links on it import, but never send a request there: they map to the same `ranobes.net` novel and story ID.
- The novel's external links show only to signed-in users, and there is no login flow. A Ranobes novel never finds its Patreon link; the user enters it by hand.
- The rating breakdown is published as percentages, not counts, so no rating distribution is stored. The site has no word count.
