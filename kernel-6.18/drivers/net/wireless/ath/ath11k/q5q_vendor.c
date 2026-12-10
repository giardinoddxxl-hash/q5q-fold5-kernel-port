// SPDX-License-Identifier: BSD-3-Clause-Clear
/* Q5Q-M188: comandi vendor QCA minimi per l'HAL Wi-Fi Qualcomm/Samsung */
#include <net/cfg80211.h>
#include <net/netlink.h>
#include "core.h"

#define Q5Q_QCA_OUI 0x001374
#define Q5Q_SUBCMD_GET_SUPPORTED_FEATURES 38
#define Q5Q_SUBCMD_GET_FEATURES 55
#define Q5Q_SUBCMD_GET_LOGGER_FEATURE_SET 76
#define Q5Q_ATTR_FEATURE_SET 1
#define Q5Q_ATTR_FEATURE_FLAGS 7
#define Q5Q_ATTR_LOGGER_SUPPORTED 1

/* bit WIFI_FEATURE_* dell'HAL legacy */
#define Q5Q_FEAT (0x0001 /* INFRA */ | 0x0002 /* INFRA_5G */ | 0x0004 /* HOTSPOT */ | \
		  0x0008 /* P2P */ | 0x0010 /* SOFT_AP */ | 0x8000 /* AP_STA */ | \
		  0x2000000 /* SCAN_RAND */)

static int q5q_reply_u32(struct wiphy *wiphy, int attr, u32 val)
{
	struct sk_buff *skb = cfg80211_vendor_cmd_alloc_reply_skb(wiphy, NLMSG_DEFAULT_SIZE);

	if (!skb)
		return -ENOMEM;
	if (nla_put_u32(skb, attr, val)) {
		kfree_skb(skb);
		return -EMSGSIZE;
	}
	return cfg80211_vendor_cmd_reply(skb);
}

static int q5q_get_supported_features(struct wiphy *wiphy, struct wireless_dev *wdev,
				      const void *data, int len)
{
	return q5q_reply_u32(wiphy, Q5Q_ATTR_FEATURE_SET, Q5Q_FEAT);
}

static int q5q_get_features(struct wiphy *wiphy, struct wireless_dev *wdev,
			    const void *data, int len)
{
	struct sk_buff *skb = cfg80211_vendor_cmd_alloc_reply_skb(wiphy, NLMSG_DEFAULT_SIZE);
	u8 flags[8] = {};

	if (!skb)
		return -ENOMEM;
	if (nla_put(skb, Q5Q_ATTR_FEATURE_FLAGS, sizeof(flags), flags)) {
		kfree_skb(skb);
		return -EMSGSIZE;
	}
	return cfg80211_vendor_cmd_reply(skb);
}

static int q5q_get_logger_features(struct wiphy *wiphy, struct wireless_dev *wdev,
				   const void *data, int len)
{
	return q5q_reply_u32(wiphy, Q5Q_ATTR_LOGGER_SUPPORTED, 0);
}

static const struct wiphy_vendor_command q5q_vendor_cmds[] = {
	{ .info = { .vendor_id = Q5Q_QCA_OUI, .subcmd = Q5Q_SUBCMD_GET_SUPPORTED_FEATURES },
	  .doit = q5q_get_supported_features, .policy = VENDOR_CMD_RAW_DATA },
	{ .info = { .vendor_id = Q5Q_QCA_OUI, .subcmd = Q5Q_SUBCMD_GET_FEATURES },
	  .doit = q5q_get_features, .policy = VENDOR_CMD_RAW_DATA },
	{ .info = { .vendor_id = Q5Q_QCA_OUI, .subcmd = Q5Q_SUBCMD_GET_LOGGER_FEATURE_SET },
	  .doit = q5q_get_logger_features, .policy = VENDOR_CMD_RAW_DATA },
};

void ath11k_q5q_vendor_register(struct wiphy *wiphy);

void ath11k_q5q_vendor_register(struct wiphy *wiphy)
{
	if (wiphy->n_vendor_commands)
		return;
	wiphy->vendor_commands = q5q_vendor_cmds;
	wiphy->n_vendor_commands = ARRAY_SIZE(q5q_vendor_cmds);
}
