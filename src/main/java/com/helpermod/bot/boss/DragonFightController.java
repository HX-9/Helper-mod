package com.helpermod.bot.boss;

import com.helpermod.bot.BotEquipmentHelper;
import com.helpermod.bot.BotFollowController;
import com.helpermod.bot.BotGlobalManager;
import com.helpermod.bot.FarmAreaManager;
import com.helpermod.bot.FarmBotController;
import com.helpermod.bot.FightBotController;
import com.helpermod.bot.combat.BotCombatManager;
import com.helpermod.bot.combat.RangedCombatHelper;
import com.helpermod.bot.food.BotFoodManager;
import com.helpermod.bot.hunt.MobHuntController;
import com.helpermod.bot.hunt.MobTypeRegistry;
import com.helpermod.bot.path.BotNavigator;
import com.helpermod.bot.path.FarmPathfinder;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * وحدة التحكم المتخصصة لقتال Ender Dragon في بُعد The End:
 * 1. تدمير End Crystals المكشوفة بالقوس/النشاب مع تبديل الزوايا للوصول للمحمية.
 * 2. قنص Ender Dragon أثناء الطيران مع الحفاظ على التموضع الآمن داخل الجزيرة بعيداً عن الـ Void.
 * 3. الاندفاع تحت جسد/ذيل Ender Dragon أثناء هبوطه فوق البوابة (Perch) وتنفيذ ضربات حرجة سريعة.
 * 4. تفادي سحب Dragon Breath (AreaEffectCloud) وإنقاذ السقوط عبر Water Bucket MLG وEnder Pearl.
 * 5. صد أي Enderman معادٍ أثناء المعركة عبر EndermanCombatHelper (نظر منخفض + سقف 2 بلوكة + درع ماء ثابت فوق المصدر).
 */
public final class DragonFightController {

    private static final DragonFightController INSTANCE = new DragonFightController();
    private static final float DRAGON_ROTATION_SPEED = 42.0f;
    private static final int FOOD_HOTBAR_SLOT = 8;

    public enum DragonStage {
        IDLE("متوقف"),
        DESTROY_CRYSTALS("1. تدمير End Crystals"),
        FIGHT_DRAGON_RANGED("2. قنص Ender Dragon في الجو"),
        PERCH_MELEE("3. هجوم قريب أثناء الهبوط (Perch)"),
        DEFEND_ENDERMAN("4. صد Enderman معادٍ");

        private final String arabicName;

        DragonStage(String arabicName) {
            this.arabicName = arabicName;
        }

        public String getArabicName() {
            return arabicName;
        }
    }

    private final BotNavigator bossNavigator = new BotNavigator();
    private final RangedCombatHelper rangedHelper = new RangedCombatHelper();
    private final EndermanCombatHelper endermanHelper = new EndermanCombatHelper();
    private final EndSurvivalGuard survivalGuard = new EndSurvivalGuard();

    private boolean active = false;
    private DragonStage currentStage = DragonStage.IDLE;

    // إعدادات قابلة للتحكم عبر الأوامر
    private boolean waterClutchEnabled = true;
    private boolean endermanWaterShieldEnabled = true;
    private boolean smartCritsEnabled = true;

    private final Map<UUID, Integer> obstructedCrystals = new HashMap<>();
    private final Map<UUID, Integer> hostileEndermen = new HashMap<>();
    private BlockPos portalCenterPos = null;
    private int crystalAttemptTicks = 0;
    private UUID lastCrystalTargetUuid = null;
    private int critJumpWaitTicks = 0;
    private int armorCheckCooldown = 0;
    private boolean isEating = false;
    private int eatingTicks = 0;
    private int lastFoodLevel = -1;
    private int hungryAlertCooldown = 0;
    private int noDragonTicks = 0;
    private int crystalsDestroyedCount = 0;
    private int lastKnownCrystalCount = -1;

    private DragonFightController() {}

    public static DragonFightController getInstance() {
        return INSTANCE;
    }

    public boolean isActive() {
        return active;
    }

    public DragonStage getCurrentStage() {
        return currentStage;
    }

    public boolean isWaterClutchEnabled() {
        return waterClutchEnabled;
    }

    public void setWaterClutchEnabled(boolean waterClutchEnabled) {
        this.waterClutchEnabled = waterClutchEnabled;
    }

    public boolean isEndermanWaterShieldEnabled() {
        return endermanWaterShieldEnabled;
    }

    public void setEndermanWaterShieldEnabled(boolean endermanWaterShieldEnabled) {
        this.endermanWaterShieldEnabled = endermanWaterShieldEnabled;
    }

    public boolean isSmartCritsEnabled() {
        return smartCritsEnabled;
    }

    public void setSmartCritsEnabled(boolean smartCritsEnabled) {
        this.smartCritsEnabled = smartCritsEnabled;
    }

    public int getCrystalsDestroyedCount() {
        return crystalsDestroyedCount;
    }

    public void start(Minecraft client) {
        if (client == null || client.player == null || client.level == null) {
            return;
        }
        String dim = FarmAreaManager.resolveDimensionId(client.level);
        if (!"minecraft:the_end".equals(dim)) {
            sendChat(client, "§e[Bot - Boss] تنبيه: أنت حالياً في §b" + FarmAreaManager.resolveDimensionId(client.level)
                + "§e ولست في §dThe End§e! انتقل إلى The End ثم شغّل الأمر، أو استمر إذا كان هناك Ender Dragon هنا.");
        }

        // إيقاف الأنشطة الأخرى لمنع أي تعارض حركي
        if (FarmBotController.getInstance().isFarming()) {
            FarmBotController.getInstance().stop(client);
        }
        if (MobHuntController.getInstance().isHunting()) {
            MobHuntController.getInstance().stop(client);
        }
        if (BotFollowController.getInstance().isFollowing()) {
            BotFollowController.getInstance().stopFollowing(client);
        }
        FightBotController.getInstance().stopDefending(client);

        resetState(client);
        this.active = true;
        this.currentStage = DragonStage.DESTROY_CRYSTALS;
        this.portalCenterPos = detectEndPortalCenter(client.level, client.player.blockPosition());
        BotGlobalManager.getInstance().clearUserControlPause();

        sendChat(client, "§5[Bot - Boss] تم تفعيل نظام قتال §dEnder Dragon §5بنجاح!");
        printReadinessReport(client);
        if (!BotGlobalManager.getInstance().isBotEnabled()) {
            sendChat(client, "§e[Bot - Boss] تنبيه: الوضع العام للمود متوقف (/bot mode off). فعّله عبر: §b/bot mode on");
        }
    }

    public void stop(Minecraft client) {
        if (!active) return;
        active = false;
        currentStage = DragonStage.IDLE;
        resetState(client);
        sendChat(client, "§c[Bot - Boss] تم إيقاف نظام قتال Ender Dragon وتحرير التحكم.");
    }

    public void pauseForUserControl(Minecraft client) {
        if (!active) return;
        bossNavigator.reset(client);
        rangedHelper.reset(client);
        isEating = false;
        eatingTicks = 0;
        lastFoodLevel = -1;
        critJumpWaitTicks = 0;
    }

    private void resetState(Minecraft client) {
        bossNavigator.reset(client);
        rangedHelper.reset(client);
        endermanHelper.reset();
        survivalGuard.reset();
        obstructedCrystals.clear();
        hostileEndermen.clear();
        portalCenterPos = null;
        crystalAttemptTicks = 0;
        lastCrystalTargetUuid = null;
        critJumpWaitTicks = 0;
        armorCheckCooldown = 0;
        isEating = false;
        eatingTicks = 0;
        lastFoodLevel = -1;
        hungryAlertCooldown = 0;
        noDragonTicks = 0;
        crystalsDestroyedCount = 0;
        lastKnownCrystalCount = -1;
        if (client != null && client.options != null) {
            BotEquipmentHelper.releaseMovementKeys(client);
            client.options.keyUse.setDown(false);
        }
    }

    public void printReadinessReport(Minecraft client) {
        if (client == null || client.player == null || client.level == null) return;
        LocalPlayer p = client.player;
        boolean hasMelee = BotEquipmentHelper.getBestSwordScore(p, false) > 0 || BotEquipmentHelper.getBestAxeScore(p, false) > 0;
        boolean hasRanged = BotEquipmentHelper.hasUsableRangedWeapon(p);
        boolean hasWater = hasItem(p, Items.WATER_BUCKET);
        boolean hasPearl = hasItem(p, Items.ENDER_PEARL);
        boolean hasFood = BotFoodManager.getInstance().hasEdibleAllowedFood(p);
        boolean hasTotem = hasItem(p, Items.TOTEM_OF_UNDYING) || p.getOffhandItem().is(Items.TOTEM_OF_UNDYING);

        sendChat(client, "§6=== [فحص جاهزية معركة Ender Dragon] ===");
        sendChat(client, "§7سلاح قريب: " + (hasMelee ? "§aجاهز" : "§cمفقود")
            + " §7| قوس/نشاب وأسهم: " + (hasRanged ? "§aجاهز" : "§eغير متوفر")
            + " §7| طعام: " + (hasFood ? "§aجاهز" : "§cمفقود"));
        sendChat(client, "§7Water Bucket (MLG/Enderman): " + (hasWater ? "§aجاهز" : "§eغير متوفر")
            + " §7| Ender Pearl: " + (hasPearl ? "§aجاهز" : "§7غير متوفر")
            + " §7| Totem: " + (hasTotem ? "§aجاهز" : "§7غير متوفر"));
    }

    public void onTick(Minecraft client) {
        if (!active || client == null) return;
        if (client.isPaused()) {
            BotEquipmentHelper.releaseMovementKeys(client);
            return;
        }

        LocalPlayer player = client.player;
        ClientLevel level = client.level;
        MultiPlayerGameMode gameMode = client.gameMode;
        if (player == null || level == null || gameMode == null || player.isDeadOrDying()) {
            bossNavigator.reset(client);
            rangedHelper.reset(client);
            return;
        }

        tickCooldowns();
        bossNavigator.tickCooldowns();
        endermanHelper.tickCooldowns();
        survivalGuard.tickCooldowns();

        // 0. حراسة البقاء في The End: إنقاذ السقوط (Water MLG / Void Pearl) وتفادي سحب Dragon Breath
        if (survivalGuard.tickSurvival(client, player, level, gameMode, waterClutchEnabled)) {
            rangedHelper.reset(client, player, gameMode);
            bossNavigator.clearPathOnly();
            return;
        }

        // حراسة التنفس في الماء
        if (bossNavigator.handleUrgentWaterBreathing(client, player, level, gameMode)) {
            rangedHelper.reset(client, player, gameMode);
            return;
        }

        // صيانة التوتم والدروع
        boolean checkArmorNow = armorCheckCooldown <= 0 && !player.isUsingItem() && !rangedHelper.isUsingRanged();
        if (checkArmorNow) {
            armorCheckCooldown = 25;
        }
        boolean totemEmergency = BotEquipmentHelper.maintainCombatSurvivalGear(player, gameMode, checkArmorNow, true);

        // تسجيل أي Enderman يهاجم البوت
        scanHostileEndermen(level, player);

        // الأكل والعلاج الذاتي (عند الحاجة وعدم وجود طوارئ توتم)
        if (!totemEmergency && !rangedHelper.isUsingRanged() && handleBossEating(client, player, gameMode)) {
            return;
        }

        // البحث عن Ender Dragon
        LivingEntity dragon = findEnderDragon(level, player);
        if (dragon == null) {
            noDragonTicks++;
            if (noDragonTicks >= 100) {
                endermanHelper.pickupActiveWaterIfAny(client, player, level, gameMode);
                sendChat(client, "§a[Bot - Boss] لا يوجد Ender Dragon نشط في المنطقة (انتصرت المعركة أو لم يظهر بعد)! إيقاف وضع البوس.");
                stop(client);
            } else {
                BotEquipmentHelper.releaseMovementKeys(client);
                BotNavigator.maintainWaterBuoyancy(client, player, level, null);
            }
            return;
        }
        noDragonTicks = 0;

        if (portalCenterPos == null) {
            portalCenterPos = detectEndPortalCenter(level, player.blockPosition());
        }

        // 1. الأولوية الفورية: الدفاع ضد Enderman معادٍ يهاجم البوت
        LivingEntity hostileEnderman = findNearestHostileEnderman(level, player);
        if (hostileEnderman != null) {
            currentStage = DragonStage.DEFEND_ENDERMAN;
            handleDefendEnderman(client, player, level, gameMode, hostileEnderman);
            return;
        } else if (endermanHelper.hasActiveWaterShield()) {
            // التقاط الماء الموضوع ضد Enderman فور زوال الخطر
            if (endermanHelper.pickupActiveWaterIfAny(client, player, level, gameMode)) {
                return;
            }
        }

        // 2. فحص End Crystals المتبقية
        List<Entity> crystals = findActiveEndCrystals(level, player);
        if (lastKnownCrystalCount != -1 && crystals.size() < lastKnownCrystalCount) {
            crystalsDestroyedCount += (lastKnownCrystalCount - crystals.size());
        }
        lastKnownCrystalCount = crystals.size();

        if (!crystals.isEmpty() && BotEquipmentHelper.hasUsableRangedWeapon(player)) {
            Entity bestCrystal = pickBestCrystalTarget(player, crystals);
            if (bestCrystal != null) {
                currentStage = DragonStage.DESTROY_CRYSTALS;
                handleDestroyCrystal(client, player, level, gameMode, bestCrystal);
                return;
            }
        }

        // 3. قتال Ender Dragon: التمييز بين مرحلة الهبوط فوق البوابة (Perch) ومرحلة الطيران
        if (isDragonPerching(dragon)) {
            currentStage = DragonStage.PERCH_MELEE;
            handleDragonPerchMelee(client, player, level, gameMode, dragon);
        } else {
            currentStage = DragonStage.FIGHT_DRAGON_RANGED;
            handleDragonRangedAndPositioning(client, player, level, gameMode, dragon);
        }
    }

    private void handleDestroyCrystal(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            Entity crystal) {
        if (!crystal.getUUID().equals(lastCrystalTargetUuid)) {
            lastCrystalTargetUuid = crystal.getUUID();
            crystalAttemptTicks = 0;
        }
        crystalAttemptTicks++;

        double dist = player.distanceTo(crystal);
        boolean hasLos = player.hasLineOfSight(crystal);

        if (hasLos && dist <= 72.0) {
            bossNavigator.clearPathOnly();
            BotEquipmentHelper.releaseMovementKeys(client);
            RangedCombatHelper.RangedStatus status = rangedHelper.tickRangedAttack(
                client, player, level, gameMode, crystal, null, false, true, 80.0
            );
            if (status == RangedCombatHelper.RangedStatus.FIRED) {
                crystalAttemptTicks = 0;
            }
            if (crystalAttemptTicks > 90) {
                obstructedCrystals.put(crystal.getUUID(), 200);
                lastCrystalTargetUuid = null;
                crystalAttemptTicks = 0;
                rangedHelper.reset(client, player, gameMode);
            }
            return;
        }

        // التحرك إلى زاوية مكشوفة حول البرج على أرضية آمنة
        rangedHelper.reset(client, player, gameMode);
        Vec3 vantage = computeSafeVantagePoint(level, player, crystal.position(), 24.0);
        BotNavigator.NavResult nav = bossNavigator.navigateTo(
            client, player, level, gameMode, vantage,
            true, 3.0, false, DRAGON_ROTATION_SPEED, true, 4000,
            FarmPathfinder.PathOptions.COMBAT_FOLLOW, false, false, null
        );
        if (nav == BotNavigator.NavResult.BLOCKED_UNREACHABLE || crystalAttemptTicks > 160) {
            obstructedCrystals.put(crystal.getUUID(), 240);
            lastCrystalTargetUuid = null;
            crystalAttemptTicks = 0;
        }
    }

    private void handleDragonPerchMelee(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            LivingEntity dragon) {
        rangedHelper.reset(client, player, gameMode);

        // التوجه نحو جانب/ذيل Ender Dragon بالقرب من البوابة وتجنب سحب Dragon Breath
        Vec3 portalVec = portalCenterPos != null ? Vec3.atCenterOf(portalCenterPos) : new Vec3(0.5, player.getY(), 0.5);
        Vec3 meleeSpot = findSafeMeleeSpotNearPortal(level, player, dragon, portalVec);

        double distToDragon = player.distanceTo(dragon);
        double eyeDist = BotEquipmentHelper.getEyeToHitboxDistance(player, dragon);
        boolean inMeleeReach = eyeDist <= 4.6 || distToDragon <= 5.5;

        // تجهيز أقوى فأس أو سيف
        int swordScore = BotEquipmentHelper.getBestSwordScore(player, false);
        int axeScore = BotEquipmentHelper.getBestAxeScore(player, false);
        boolean useSword = swordScore >= axeScore && swordScore > 0;
        if (useSword) {
            BotEquipmentHelper.ensureBestSwordInMainHand(player, gameMode, false, 0);
        } else {
            BotEquipmentHelper.ensureBestAxeInMainHand(player, gameMode, false, 0);
        }

        if (inMeleeReach && !EndSurvivalGuard.isPositionInBreathCloud(level, player.position())) {
            bossNavigator.clearPathOnly();
            BotEquipmentHelper.releaseMovementKeys(client);
            BotEquipmentHelper.smoothLookAt(player, dragon.getX(), dragon.getY() + 1.4, dragon.getZ(), 55.0f);

            float charge = player.getAttackStrengthScale(0.0f);
            float reqCharge = useSword ? 0.85f : 0.90f;

            boolean inWater = BotNavigator.isEntityInWater(level, player);
            boolean canCrit = smartCritsEnabled && !inWater && player.getHealth() > 10.0f
                && BotNavigator.isCeilingClear(level, player.blockPosition());
            boolean fallingCrit = !player.onGround() && player.getDeltaMovement().y < -0.04;

            if (canCrit && player.onGround() && charge >= 0.72f && critJumpWaitTicks <= 0) {
                client.options.keyJump.setDown(true);
                critJumpWaitTicks = 12;
                return;
            }
            if (canCrit && !player.onGround() && !fallingCrit && critJumpWaitTicks > 3) {
                client.options.keyJump.setDown(false);
                return;
            }

            if (charge >= reqCharge) {
                BotCombatManager.releaseShield(client, player, gameMode);
                gameMode.attack(player, dragon);
                player.swing(InteractionHand.MAIN_HAND);
                critJumpWaitTicks = 0;
            }
            return;
        }

        bossNavigator.navigateTo(
            client, player, level, gameMode, meleeSpot,
            true, 1.8, false, DRAGON_ROTATION_SPEED, true, 4000,
            FarmPathfinder.PathOptions.COMBAT_FOLLOW, false, false, null
        );
    }

    private void handleDragonRangedAndPositioning(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            LivingEntity dragon) {
        Vec3 portalVec = portalCenterPos != null ? Vec3.atCenterOf(portalCenterPos) : new Vec3(0.5, player.getY(), 0.5);
        double distFromPortal = Math.hypot(player.getX() - portalVec.x, player.getZ() - portalVec.z);

        // الحفاظ على التموضع الآمن داخل الجزيرة (ليس قريباً جداً من الحافة ولا بعيداً عن البوابة)
        if (distFromPortal > 32.0) {
            rangedHelper.reset(client, player, gameMode);
            Vec3 safeInward = computeSafeVantagePoint(level, player, portalVec, 18.0);
            bossNavigator.navigateTo(
                client, player, level, gameMode, safeInward,
                true, 3.0, false, DRAGON_ROTATION_SPEED, true, 4000,
                FarmPathfinder.PathOptions.COMBAT_FOLLOW, false, false, null
            );
            return;
        }

        // قنص Ender Dragon في الجو عند وجود سلاح مدى وخط رؤية واضح
        double distToDragon = player.distanceTo(dragon);
        if (BotEquipmentHelper.hasUsableRangedWeapon(player) && distToDragon <= 60.0 && player.hasLineOfSight(dragon)) {
            bossNavigator.clearPathOnly();
            BotEquipmentHelper.releaseMovementKeys(client);
            rangedHelper.tickRangedAttack(client, player, level, gameMode, dragon, null, false, true, 65.0);
            return;
        }

        rangedHelper.reset(client, player, gameMode);
        // الانتظار بزاوية نظر منخفضة قليلاً لتفادي استثارة Enderman عشوائياً أثناء مراقبة Ender Dragon
        if (distFromPortal > 18.0) {
            bossNavigator.navigateTo(
                client, player, level, gameMode, portalVec,
                false, 12.0, false, DRAGON_ROTATION_SPEED, true, 3000,
                FarmPathfinder.PathOptions.COMBAT_FOLLOW, false, false, null
            );
        } else {
            BotEquipmentHelper.releaseMovementKeys(client);
            BotNavigator.maintainWaterBuoyancy(client, player, level, null);
            if (player.getXRot() < 12.0f && player.getXRot() > -12.0f) {
                player.setXRot(15.0f);
            }
        }
    }

    private void handleDefendEnderman(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            LivingEntity enderman) {
        rangedHelper.reset(client, player, gameMode);

        // 1. تفعيل درع الماء الآمن (مثبّت فوق بلوكة المصدر كي لا يدفعه التيار) عند الخطر
        boolean waterEmergency = endermanWaterShieldEnabled
            && (player.getHealth() <= 11.0f || EndermanCombatHelper.countNearbyEndermen(level, player, 6.0) >= 2);
        if (endermanHelper.tickSafeWaterShield(client, player, level, gameMode, waterEmergency)) {
            return;
        }

        // 2. البحث عن سقف بلوكتين قريب إن وُجد دون مغادرة درع الماء النشط
        if (!endermanHelper.hasActiveWaterShield()) {
            BlockPos roof = EndermanCombatHelper.findNearbyTwoBlockRoof(level, player, 6);
            if (roof != null && player.distanceToSqr(roof.getX() + 0.5, roof.getY(), roof.getZ() + 0.5) > 1.2 * 1.2) {
                bossNavigator.navigateTo(
                    client, player, level, gameMode, Vec3.atBottomCenterOf(roof),
                    true, 0.8, false, DRAGON_ROTATION_SPEED, false, 2000,
                    FarmPathfinder.PathOptions.COMBAT_FOLLOW, false, false, null
                );
                BotEquipmentHelper.smoothLookAt(player, enderman.getX(), EndermanCombatHelper.getSafeAimY(enderman), enderman.getZ(), 50.0f);
                return;
            }
        }

        // 3. قتال قريب مع تصويب النظر نحو الجذع/القدمين
        BotEquipmentHelper.ensureBestSwordInMainHand(player, gameMode, true, 0);
        double eyeDist = BotEquipmentHelper.getEyeToHitboxDistance(player, enderman);
        double dist = player.distanceTo(enderman);

        BotEquipmentHelper.smoothLookAt(player, enderman.getX(), EndermanCombatHelper.getSafeAimY(enderman), enderman.getZ(), 55.0f);
        if (eyeDist <= 3.0 && dist <= 3.7) {
            if (!endermanHelper.hasActiveWaterShield()) {
                bossNavigator.clearPathOnly();
                BotEquipmentHelper.releaseMovementKeys(client);
            }
            if (player.getAttackStrengthScale(0.0f) >= 0.85f) {
                BotCombatManager.releaseShield(client, player, gameMode);
                gameMode.attack(player, enderman);
                player.swing(InteractionHand.MAIN_HAND);
            } else if (BotEquipmentHelper.isShieldReady(player)) {
                BotCombatManager.raiseShield(client, player, gameMode);
            }
        } else if (!endermanHelper.hasActiveWaterShield()) {
            bossNavigator.navigateTo(
                client, player, level, gameMode, enderman.position(),
                true, 1.8, false, DRAGON_ROTATION_SPEED, false, 3000,
                FarmPathfinder.PathOptions.COMBAT_FOLLOW, false, false, null
            );
        }
    }

    private boolean isDragonPerching(LivingEntity dragon) {
        if (dragon == null) return false;
        Vec3 portal = portalCenterPos != null ? Vec3.atCenterOf(portalCenterPos) : new Vec3(0.5, 64.0, 0.5);
        double horizDist = Math.hypot(dragon.getX() - portal.x, dragon.getZ() - portal.z);
        double yDiff = dragon.getY() - portal.y;
        double speedSq = dragon.getDeltaMovement().lengthSqr();
        return horizDist <= 7.0 && yDiff >= -3.0 && yDiff <= 7.0 && speedSq < 0.08;
    }

    private Vec3 findSafeMeleeSpotNearPortal(ClientLevel level, LocalPlayer player, LivingEntity dragon, Vec3 portalVec) {
        double dx = player.getX() - dragon.getX();
        double dz = player.getZ() - dragon.getZ();
        double len = Math.hypot(dx, dz);
        double ux = len > 0.1 ? dx / len : 1.0;
        double uz = len > 0.1 ? dz / len : 0.0;

        Vec3 preferred = new Vec3(dragon.getX() + ux * 3.2, portalVec.y, dragon.getZ() + uz * 3.2);
        if (!EndSurvivalGuard.isPositionInBreathCloud(level, preferred)) {
            return preferred;
        }
        // تجربة 4 اتجاهات حول البوابة لتفادي سحابة Dragon Breath
        double[][] offsets = {{4.0, 0.0}, {-4.0, 0.0}, {0.0, 4.0}, {0.0, -4.0}};
        for (double[] off : offsets) {
            Vec3 cand = new Vec3(portalVec.x + off[0], portalVec.y, portalVec.z + off[1]);
            if (!EndSurvivalGuard.isPositionInBreathCloud(level, cand)) {
                return cand;
            }
        }
        return preferred;
    }

    private Vec3 computeSafeVantagePoint(ClientLevel level, LocalPlayer player, Vec3 targetPos, double preferredDist) {
        double dx = player.getX() - targetPos.x;
        double dz = player.getZ() - targetPos.z;
        double len = Math.hypot(dx, dz);
        double ux = len > 0.1 ? dx / len : 1.0;
        double uz = len > 0.1 ? dz / len : 0.0;
        int x = (int) Math.round(targetPos.x + ux * preferredDist);
        int z = (int) Math.round(targetPos.z + uz * preferredDist);
        int refY = player.blockPosition().getY();
        for (int dy = 8; dy >= -8; dy--) {
            BlockPos feet = new BlockPos(x, refY + dy, z);
            if (FarmPathfinder.isFeetPassable(level, feet)
                    && FarmPathfinder.isPassable(level, feet.above())
                    && !level.getBlockState(feet.below()).isAir()
                    && !FarmPathfinder.isHazard(level.getBlockState(feet.below()))
                    && !EndSurvivalGuard.isPositionInBreathCloud(level, Vec3.atBottomCenterOf(feet))) {
                return Vec3.atBottomCenterOf(feet);
            }
        }
        return new Vec3(0.5, refY, 0.5);
    }

    private void scanHostileEndermen(ClientLevel level, LocalPlayer player) {
        if (player.hurtTime > 0 && player.getLastHurtByMob() != null
                && EndermanCombatHelper.isEnderman(player.getLastHurtByMob())) {
            hostileEndermen.put(player.getLastHurtByMob().getUUID(), 320);
        }
        AABB box = player.getBoundingBox().inflate(9.0, 4.0, 9.0);
        for (LivingEntity e : level.getEntitiesOfClass(LivingEntity.class, box)) {
            if (!e.isAlive() || e.isRemoved() || !EndermanCombatHelper.isEnderman(e)) continue;
            if (BotCombatManager.isNeutralMobActivelyHostile(e, player, null)) {
                hostileEndermen.put(e.getUUID(), 260);
            }
        }
    }

    private LivingEntity findNearestHostileEnderman(ClientLevel level, LocalPlayer player) {
        if (hostileEndermen.isEmpty()) return null;
        LivingEntity best = null;
        double bestDistSq = Double.MAX_VALUE;
        AABB box = player.getBoundingBox().inflate(18.0, 8.0, 18.0);
        for (LivingEntity e : level.getEntitiesOfClass(LivingEntity.class, box)) {
            if (!e.isAlive() || e.isRemoved() || !hostileEndermen.containsKey(e.getUUID())) continue;
            double d = player.distanceToSqr(e);
            if (d < bestDistSq) {
                bestDistSq = d;
                best = e;
            }
        }
        return best;
    }

    private static LivingEntity findEnderDragon(ClientLevel level, LocalPlayer player) {
        AABB box = player.getBoundingBox().inflate(150.0, 120.0, 150.0);
        for (LivingEntity e : level.getEntitiesOfClass(LivingEntity.class, box)) {
            if (e.isAlive() && !e.isRemoved() && "minecraft:ender_dragon".equals(MobTypeRegistry.getCanonicalMobId(e))) {
                return e;
            }
        }
        return null;
    }

    private static List<Entity> findActiveEndCrystals(ClientLevel level, LocalPlayer player) {
        List<Entity> list = new ArrayList<>();
        AABB box = player.getBoundingBox().inflate(128.0, 110.0, 128.0);
        for (Entity e : level.getEntities(player, box)) {
            if (e.isAlive() && !e.isRemoved() && "minecraft:end_crystal".equals(MobTypeRegistry.getCanonicalMobId(e))) {
                list.add(e);
            }
        }
        return list;
    }

    private Entity pickBestCrystalTarget(LocalPlayer player, List<Entity> crystals) {
        List<Entity> candidates = new ArrayList<>();
        for (Entity c : crystals) {
            if (!obstructedCrystals.containsKey(c.getUUID())) {
                candidates.add(c);
            }
        }
        if (candidates.isEmpty()) {
            return null;
        }
        candidates.sort(Comparator
            .comparing((Entity c) -> !player.hasLineOfSight(c))
            .thenComparingDouble(player::distanceToSqr));
        return candidates.get(0);
    }

    private static BlockPos detectEndPortalCenter(ClientLevel level, BlockPos fallback) {
        for (int y = 52; y <= 76; y++) {
            BlockPos check = new BlockPos(0, y, 0);
            if (level.getBlockState(check).is(Blocks.BEDROCK)) {
                return check.above(2);
            }
        }
        return new BlockPos(0, fallback != null ? fallback.getY() : 64, 0);
    }

    private boolean handleBossEating(Minecraft client, LocalPlayer player, MultiPlayerGameMode gameMode) {
        int food = player.getFoodData().getFoodLevel();
        float health = player.getHealth();
        boolean needFood = food <= 14 || (isEating && player.getFoodData().needsFood()) || (health < 14.0f && player.getFoodData().needsFood());
        if (!needFood) {
            stopBossEating(client, player, gameMode);
            return false;
        }
        BotFoodManager foodMgr = BotFoodManager.getInstance();
        if (!foodMgr.hasEdibleAllowedFood(player)) {
            stopBossEating(client, player, gameMode);
            if (hungryAlertCooldown <= 0) {
                sendChat(client, "§e[Bot - Boss] لا يوجد طعام مسموح في الحقيبة أثناء قتال Ender Dragon!");
                hungryAlertCooldown = 800;
            }
            return false;
        }
        int foodSlot = foodMgr.ensureBestFoodInHotbar(player, gameMode, FOOD_HOTBAR_SLOT, -1);
        if (foodSlot == -1) {
            stopBossEating(client, player, gameMode);
            return false;
        }
        BotEquipmentHelper.selectHotbarSlot(player, foodSlot);
        if (isEating && lastFoodLevel != -1 && food > lastFoodLevel) {
            eatingTicks = 0;
        }
        lastFoodLevel = food;
        isEating = true;
        eatingTicks++;
        client.options.keyUse.setDown(true);
        if (!player.isUsingItem()) {
            gameMode.useItem(player, InteractionHand.MAIN_HAND);
            player.startUsingItem(InteractionHand.MAIN_HAND);
        }
        if (eatingTicks > 45) {
            stopBossEating(client, player, gameMode);
        }
        return true;
    }

    private void stopBossEating(Minecraft client, LocalPlayer player, MultiPlayerGameMode gameMode) {
        if (!isEating) return;
        isEating = false;
        eatingTicks = 0;
        lastFoodLevel = -1;
        if (client != null && client.options != null) {
            client.options.keyUse.setDown(false);
        }
        if (player != null && player.isUsingItem() && !player.getUseItem().is(Items.SHIELD)) {
            if (gameMode != null) gameMode.releaseUsingItem(player);
            player.stopUsingItem();
        }
    }

    private void tickCooldowns() {
        if (critJumpWaitTicks > 0) critJumpWaitTicks--;
        if (armorCheckCooldown > 0) armorCheckCooldown--;
        if (hungryAlertCooldown > 0) hungryAlertCooldown--;
        decrementMap(obstructedCrystals);
        decrementMap(hostileEndermen);
    }

    private static void decrementMap(Map<UUID, Integer> map) {
        var it = map.entrySet().iterator();
        while (it.hasNext()) {
            var e = it.next();
            int next = e.getValue() - 1;
            if (next <= 0) it.remove();
            else e.setValue(next);
        }
    }

    private static boolean hasItem(LocalPlayer player, Item item) {
        Inventory inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && s.is(item)) return true;
        }
        return false;
    }

    private static void sendChat(Minecraft client, String msg) {
        if (client != null && client.player != null) {
            client.player.sendSystemMessage(Component.literal(msg));
        }
    }
}
