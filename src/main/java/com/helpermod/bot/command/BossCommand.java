package com.helpermod.bot.command;

import com.helpermod.bot.boss.DragonFightController;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.client.Minecraft;

public final class BossCommand {

    private BossCommand() {}

    public static LiteralArgumentBuilder<FabricClientCommandSource> build() {
        return LiteralArgumentBuilder.<FabricClientCommandSource>literal("boss")
            .executes(BossCommand::sendHelp)
            .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("dragon")
                .executes(BossCommand::executeStatus)
                .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("start")
                    .executes(BossCommand::executeStart))
                .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("stop")
                    .executes(BossCommand::executeStop))
                .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("status")
                    .executes(BossCommand::executeStatus))
                .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("prep")
                    .executes(BossCommand::executePrep))
                .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("water_clutch")
                    .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("on")
                        .executes(ctx -> executeToggleWaterClutch(ctx, true)))
                    .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("off")
                        .executes(ctx -> executeToggleWaterClutch(ctx, false))))
                .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("enderman_water")
                    .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("on")
                        .executes(ctx -> executeToggleEndermanWater(ctx, true)))
                    .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("off")
                        .executes(ctx -> executeToggleEndermanWater(ctx, false))))
                .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("smart_crits")
                    .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("on")
                        .executes(ctx -> executeToggleSmartCrits(ctx, true)))
                    .then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("off")
                        .executes(ctx -> executeToggleSmartCrits(ctx, false)))));
    }

    private static int sendHelp(CommandContext<FabricClientCommandSource> context) {
        FabricClientCommandSource s = context.getSource();
        BotCommandHelpers.send(s, "§5=== [أوامر قتال البوس - /bot boss] ===");
        BotCommandHelpers.send(s, "§d/bot boss dragon start | stop | status | prep §7- تشغيل/إيقاف/فحص جاهزية قتال Ender Dragon");
        BotCommandHelpers.send(s, "§d/bot boss dragon water_clutch <on|off> §7- تفعيل/تعطيل إنقاذ السقوط بـ Water Bucket MLG");
        BotCommandHelpers.send(s, "§d/bot boss dragon enderman_water <on|off> §7- تفعيل/تعطيل درع الماء المثبّت فوق المصدر ضد Enderman");
        BotCommandHelpers.send(s, "§d/bot boss dragon smart_crits <on|off> §7- تفعيل/تعطيل الضربات الحرجة أثناء Perch");
        return 1;
    }

    private static int executeStart(CommandContext<FabricClientCommandSource> context) {
        DragonFightController.getInstance().start(Minecraft.getInstance());
        return 1;
    }

    private static int executeStop(CommandContext<FabricClientCommandSource> context) {
        if (!DragonFightController.getInstance().isActive()) {
            BotCommandHelpers.send(context.getSource(), "§e[Bot - Boss] وضع قتال Ender Dragon متوقف بالفعل!");
            return 1;
        }
        DragonFightController.getInstance().stop(Minecraft.getInstance());
        return 1;
    }

    private static int executePrep(CommandContext<FabricClientCommandSource> context) {
        DragonFightController.getInstance().printReadinessReport(Minecraft.getInstance());
        return 1;
    }

    private static int executeStatus(CommandContext<FabricClientCommandSource> context) {
        DragonFightController ctrl = DragonFightController.getInstance();
        FabricClientCommandSource s = context.getSource();
        BotCommandHelpers.send(s, "§5=== [حالة قتال Ender Dragon] ===");
        BotCommandHelpers.send(s, "§7الحالة: " + (ctrl.isActive() ? "§aنشط (" + ctrl.getCurrentStage().getArabicName() + ")" : "§cمتوقف"));
        BotCommandHelpers.send(s, "§7End Crystals المدمرة في الجلسة: §e" + ctrl.getCrystalsDestroyedCount());
        BotCommandHelpers.send(s, "§7Water MLG=" + (ctrl.isWaterClutchEnabled() ? "§aON" : "§cOFF")
            + " §7| درع الماء لـ Enderman=" + (ctrl.isEndermanWaterShieldEnabled() ? "§aON" : "§cOFF")
            + " §7| ضربات حرجة=" + (ctrl.isSmartCritsEnabled() ? "§aON" : "§cOFF"));
        return 1;
    }

    private static int executeToggleWaterClutch(CommandContext<FabricClientCommandSource> ctx, boolean val) {
        DragonFightController.getInstance().setWaterClutchEnabled(val);
        BotCommandHelpers.send(ctx.getSource(), "§a[Bot - Boss] إنقاذ السقوط بـ Water Bucket MLG: " + (val ? "§aمفعل" : "§cمعطل"));
        return 1;
    }

    private static int executeToggleEndermanWater(CommandContext<FabricClientCommandSource> ctx, boolean val) {
        DragonFightController.getInstance().setEndermanWaterShieldEnabled(val);
        BotCommandHelpers.send(ctx.getSource(), "§a[Bot - Boss] درع الماء الآمن ضد Enderman: " + (val ? "§aمفعل" : "§cمعطل"));
        return 1;
    }

    private static int executeToggleSmartCrits(CommandContext<FabricClientCommandSource> ctx, boolean val) {
        DragonFightController.getInstance().setSmartCritsEnabled(val);
        BotCommandHelpers.send(ctx.getSource(), "§a[Bot - Boss] الضربات الحرجة ضد Ender Dragon: " + (val ? "§aمفعل" : "§cمعطل"));
        return 1;
    }
}
