// SPDX-License-Identifier: GPL-2.0-only
/*
 * I2C eUSB2 repeater for the TI part used in the Samsung Galaxy Z Fold5.
 * Power order and board tuning follow the Samsung vendor implementation.
 */
#include <linux/delay.h>
#include <linux/gpio/consumer.h>
#include <linux/i2c.h>
#include <linux/module.h>
#include <linux/of.h>
#include <linux/phy/phy.h>
#include <linux/regmap.h>
#include <linux/regulator/consumer.h>

#define TI_EUSB2_REV_ID		0xb0

struct ti_eusb2 {
	struct device *dev;
	struct gpio_desc *reset;
	struct regmap *regs;
	struct regulator *vdd18;
	struct regulator *vdd3;
	struct reg_sequence tuning[4];
	bool vdd18_enabled;
	bool vdd3_enabled;
};

static int ti_eusb2_remove_power(struct ti_eusb2 *rpt)
{
	int ret;

	gpiod_set_value_cansleep(rpt->reset, 1);

	if (rpt->vdd3_enabled) {
		ret = regulator_disable(rpt->vdd3);
		if (ret)
			return ret;

		rpt->vdd3_enabled = false;
	}
	if (rpt->vdd18_enabled) {
		ret = regulator_disable(rpt->vdd18);
		if (ret)
			return ret;

		rpt->vdd18_enabled = false;
	}
	return 0;
}

static int ti_eusb2_init(struct phy *phy)
{
	struct ti_eusb2 *rpt = phy_get_drvdata(phy);
	unsigned int revision;
	int ret;

	if (!rpt->vdd18_enabled) {
		ret = regulator_enable(rpt->vdd18);
		if (ret)
			return ret;

		rpt->vdd18_enabled = true;
	}
	if (!rpt->vdd3_enabled) {
		ret = regulator_enable(rpt->vdd3);
		if (ret)
			goto power_off;

		rpt->vdd3_enabled = true;
	}

	gpiod_set_value_cansleep(rpt->reset, 0);
	usleep_range(3000, 3500);

	ret = regmap_read(rpt->regs, TI_EUSB2_REV_ID, &revision);
	if (ret)
		goto power_off;
	if (revision == 0 || revision == 0xff) {
		ret = -ENODEV;
		goto power_off;
	}

	ret = regmap_multi_reg_write(rpt->regs, rpt->tuning,
				     ARRAY_SIZE(rpt->tuning));
	if (ret)
		goto power_off;

	dev_dbg(rpt->dev, "repeater initialized, revision %#x\n", revision);
	return 0;

power_off:
	if (ti_eusb2_remove_power(rpt))
		dev_err(rpt->dev, "failed to remove repeater power after init error\n");

	return ret;
}

static int ti_eusb2_exit(struct phy *phy)
{
	return ti_eusb2_remove_power(phy_get_drvdata(phy));
}

static const struct phy_ops ti_eusb2_phy_ops = {
	.init = ti_eusb2_init,
	.exit = ti_eusb2_exit,
	.owner = THIS_MODULE,
};

static const struct regmap_config ti_eusb2_regmap_config = {
	.reg_bits = 8,
	.val_bits = 8,
	.max_register = TI_EUSB2_REV_ID,
};

static int ti_eusb2_parse_tuning(struct ti_eusb2 *rpt)
{
	static const u32 registers[] = { 0x70, 0x71, 0x73, 0x79 };
	struct device_node *node = rpt->dev->of_node;
	u32 cells[ARRAY_SIZE(registers) * 2];
	size_t i;
	int ret;

	if (of_property_count_u32_elems(node, "ti,register-init") != ARRAY_SIZE(cells))
		return -EINVAL;

	ret = of_property_read_u32_array(node, "ti,register-init", cells,
					 ARRAY_SIZE(cells));
	if (ret)
		return ret;

	for (i = 0; i < ARRAY_SIZE(registers); i++) {
		if (cells[2 * i] != registers[i] || cells[2 * i + 1] > 0xff)
			return -EINVAL;

		rpt->tuning[i].reg = cells[2 * i];
		rpt->tuning[i].def = cells[2 * i + 1];
	}

	return 0;
}

static int ti_eusb2_probe(struct i2c_client *client)
{
	struct device *dev = &client->dev;
	struct phy_provider *provider;
	struct ti_eusb2 *rpt;
	struct phy *phy;
	int ret;

	rpt = devm_kzalloc(dev, sizeof(*rpt), GFP_KERNEL);
	if (!rpt)
		return -ENOMEM;

	rpt->dev = dev;
	ret = ti_eusb2_parse_tuning(rpt);
	if (ret)
		return dev_err_probe(dev, ret, "invalid repeater tuning\n");

	rpt->vdd18 = devm_regulator_get(dev, "vdd18");
	if (IS_ERR(rpt->vdd18))
		return dev_err_probe(dev, PTR_ERR(rpt->vdd18), "missing vdd18\n");

	rpt->vdd3 = devm_regulator_get(dev, "vdd3");
	if (IS_ERR(rpt->vdd3))
		return dev_err_probe(dev, PTR_ERR(rpt->vdd3), "missing vdd3\n");

	rpt->reset = devm_gpiod_get(dev, "reset", GPIOD_OUT_HIGH);
	if (IS_ERR(rpt->reset))
		return dev_err_probe(dev, PTR_ERR(rpt->reset), "missing reset GPIO\n");

	rpt->regs = devm_regmap_init_i2c(client, &ti_eusb2_regmap_config);
	if (IS_ERR(rpt->regs))
		return PTR_ERR(rpt->regs);

	phy = devm_phy_create(dev, NULL, &ti_eusb2_phy_ops);
	if (IS_ERR(phy))
		return PTR_ERR(phy);

	phy_set_drvdata(phy, rpt);
	provider = devm_of_phy_provider_register(dev, of_phy_simple_xlate);

	return PTR_ERR_OR_ZERO(provider);
}

static const struct of_device_id ti_eusb2_of_match[] = {
	{ .compatible = "ti,eusb2-repeater" },
	{ }
};
MODULE_DEVICE_TABLE(of, ti_eusb2_of_match);

static struct i2c_driver ti_eusb2_driver = {
	.probe = ti_eusb2_probe,
	.driver = {
		.name = "ti-eusb2-repeater",
		.of_match_table = ti_eusb2_of_match,
	},
};
module_i2c_driver(ti_eusb2_driver);

MODULE_DESCRIPTION("TI I2C eUSB2 repeater driver");
MODULE_LICENSE("GPL");
