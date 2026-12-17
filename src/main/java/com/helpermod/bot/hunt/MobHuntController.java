package com.helpermod.bot.hunt;

import com.helpermod.bot.BotContainerHelper;
import com.helpermod.bot.BotEquipmentHelper;
import com.helpermod.bot.BotFollowController;
import com.helpermod.bot.BotGlobalManager;
import com.helpermod.bot.FarmAreaManager;
import com.helpermod.bot.FarmBotController;
import com.helpermod.bot.FarmGearManager;
import com.helpermod.bot.FightBotController;
import com.helpermod.bot.boss.EndermanCombatHelper;
import com.helpermod.bot.combat.BotCombatManager;
import com.helpermod.bot.combat.RangedCombatHelper;
import com.helpermod.bot.food.BotFoodManager;
import com.helpermod.bot.friend.BotFriendManager;
import com.helpermod.bot.path.BotNavigator;
import com.helpermod.bot.path.FarmPathfinder;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.NeutralMob;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * وحدة التحكم بوضع صيد وتجميع الموبات والحيوانات (Mob Hunt & Gathering Controller):
 * - تدعم 3 أنماط تشغيل: مناطق/حظائر محددة (ZONE)، دورية حول نقطة (PATROL)، أو نقطة تجميع ثابتة (SPOT).
 * - تبحث بنظام موجات متدرج موزون وتتفادى الأهداف المحجوزة في الكهوف.
 * - تحترم قواعد حماية الصغار والمروّضة والمسمّاة وإبقاء زوجين داخل الحظائر.
 * - تجمع الغنائم تلقائياً وتفرغها في الصناديق المخصصة مع حماية الأسلحة والأدوات والطعام والدرع والتوتم.
 */
public class MobHuntController {

    private static final MobHuntController INSTANCE = new MobHuntController();
    private static final float HUNT_ROTATION_SPEED = 36.0f;
    private static final int FOOD_HOTBAR_SLOT = 8;

    public enum HuntStage {
        SEARCH_AND_HUNT("1. البحث والصيد"),
        BREED_AND_SHEAR("1.5. تكاثر وجزّ الحظائر"),
        COLLECT_DROPS("2. تجميع الغنائم"),
        PATROL_SWEEP("3. الدورية والتمشيط"),
        DEPOSIT_LOOT("4. تفريغ الغنائم في الصندوق"),
        SLEEP("5. النوم في السرير"),
        RETREAT("6. انسحاب تكتيكي آمن");

        private final String arabicName;

        HuntStage(String arabicName) {
            this.arabicName = arabicName;
        }

        public String getArabicName() {
            return arabicName;
        }
    }

    private final BotNavigator huntNavigator = new BotNavigator();
    private final RangedCombatHelper rangedHelper = new RangedCombatHelper();
    private final EndermanCombatHelper endermanHelper = new EndermanCombatHelper();

    private boolean running = false;
    private HuntConfigManager.HuntMode activeMode = HuntConfigManager.HuntMode.PATROL;
    private HuntStage currentStage = HuntStage.SEARCH_AND_HUNT;
    private BlockPos homePos = null;
    private String lastContextSignature = null;

    private UUID lockedTargetUUID = null;
    private int targetLockTicks = 0;
    private UUID lastAttackedTargetUUID = null;
    private BlockPos lastAttackedTargetPos = null;
    private final Map<UUID, Integer> unreachableTargets = new HashMap<>();
    private final Map<UUID, Integer> selfDefenseAttackers = new HashMap<>();
    private BlockPos lastKillCenter = null;

    private ItemEntity lockedDrop = null;
    private int dropStuckTicks = 0;
    private int pendingDropWaitTicks = 0;
    private int ignoredDropResetTicks = 0;
    private final Set<Integer> ignoredDropIds = new HashSet<>();

    private int patrolSectorIndex = 0;
    private int zonePatrolIndex = 0;
    private BlockPos currentPatrolWaypoint = null;
    private int patrolWaypointTicks = 0;
    private int waitCooldownTicks = 0;

    private final Set<BlockPos> visitedDepositChests = new HashSet<>();
    private final BotContainerHelper.ChestTransferSession lootChestSession = new BotContainerHelper.ChestTransferSession();
    private BlockPos targetDepositChestPos = null;
    private int depositTimeoutTicks = 0;
    private int lootOpenCooldownTicks = 0;
    private int lootChestAimTicks = 0;
    private int lootDepositKeptAmmoSlot = -1;
    private int lootDepositGoalBeforeCount = 0;
    private int totalLootMovedInCycle = 0;
    private int lootDepositRetryCooldownTicks = 0;
    private boolean fullChestWarned = false;

    private boolean isEating = false;
    private int eatingTicks = 0;
    private int lastFoodLevel = -1;
    private int hungryAlertCooldown = 0;
    private int armorCheckCooldown = 0;
    private int proactiveThreatScanCooldown = 0;
    private int arrowDefenseCooldown = 0;
    private int shieldSwapCooldown = 0;

    private UUID fleeingCreeperUUID = null;
    private Vec3 creeperFleeStartPos = null;
    private Vec3 creeperFleeDir = null;
    private int creeperFleeTicks = 0;
    private int creeperJumpCooldown = 0;

    private int nightTicks = 0;
    private BlockPos targetBedPos = null;
    private boolean bedAlertSent = false;
    private int killCount = 0;

    // إحصائيات الجلسة، الأهداف بالكمية، ذاكرة النقاط الغنية، والتكاثر والجز والانسحاب
    private long sessionStartMs = 0L;
    private int sessionDepositedItems = 0;
    private int goalDepositedCount = 0;
    private int goalBaselineInventoryCount = 0;
    private boolean goalCompletedPendingDeposit = false;
    private int breedCount = 0;
    private int shearCount = 0;
    private int comboKillsWithoutCollect = 0;
    private final List<BlockPos> huntHotspots = new ArrayList<>();
    private int hotspotVisitCounter = 0;
    private final Map<UUID, Integer> recentlyBredAnimals = new HashMap<>();
    private final Map<UUID, Integer> recentlyShearedSheep = new HashMap<>();
    private int breedInteractCooldown = 0;
    private int breedStageTicks = 0;
    private int critJumpWaitTicks = 0;
    private int rangedStrafeTicks = 0;
    private boolean rangedStrafeRight = true;
    private int retreatTicks = 0;
    private String retreatReason = null;

    private MobHuntController() {}

    public static MobHuntController getInstance() {
        return INSTANCE;
    }

    public boolean isHunting() {
        return running;
    }

    public HuntStage getCurrentStage() {
        return currentStage;
    }

    public HuntConfigManager.HuntMode getActiveMode() {
        return activeMode;
    }

    public BlockPos getHomePos() {
        return homePos;
    }

    public int getKillCount() {
        return killCount;
    }

    public int getSessionDepositedItems() {
        return sessionDepositedItems;
    }

    public int getBreedCount() {
        return breedCount;
    }

    public int getShearCount() {
        return shearCount;
    }

    public long getSessionDurationSeconds() {
        if (!running || sessionStartMs <= 0L) return 0L;
        return Math.max(1L, (System.currentTimeMillis() - sessionStartMs) / 1000L);
    }

    public int getGoalProgressCount(LocalPlayer player) {
        HuntConfigManager config = HuntConfigManager.getInstance();
        if (!config.hasLootGoal() || player == null) return 0;
        int inInv = countItemByCanonicalId(player, config.getGoalItemId());
        return Math.max(0, (inInv - goalBaselineInventoryCount) + goalDepositedCount);
    }

    public void start(Minecraft client, HuntConfigManager.HuntMode requestedMode) {
        if (client == null || client.player == null || client.level == null) {
            return;
        }
        HuntConfigManager config = HuntConfigManager.getInstance();
        config.updateContext(client);

        if (config.getTargetMobIds().isEmpty()) {
            sendChatMessage(client, "§c[Bot - Hunt] قائمة الموبات المستهدفة فارغة! أضف أهدافاً أولاً مثل: §e/bot hunt target add animals");
            return;
        }

        List<HuntZone> activeZones = config.getActiveZones();
        HuntConfigManager.HuntMode resolvedMode = requestedMode;
        if (resolvedMode == null) {
            resolvedMode = !activeZones.isEmpty()
                ? HuntConfigManager.HuntMode.ZONE
                : HuntConfigManager.HuntMode.PATROL;
        }
        if (resolvedMode == HuntConfigManager.HuntMode.ZONE && activeZones.isEmpty()) {
            sendChatMessage(client, "§c[Bot - Hunt] لا توجد مناطق صيد مفعلة في هذا البُعد! أنشئ منطقة عبر /bot hunt area أو شغّل وضع الدورية: §b/bot hunt start patrol");
            return;
        }

        if (FarmBotController.getInstance().isFarming()) {
            if (FarmBotController.getInstance().requestLeaveForActivity(client, FarmGearManager.PendingActivity.hunt(resolvedMode))) {
                return;
            }
        }
        startImmediate(client, resolvedMode);
    }

    public void startImmediate(Minecraft client, HuntConfigManager.HuntMode requestedMode) {
        if (client == null || client.player == null || client.level == null) {
            return;
        }
        HuntConfigManager config = HuntConfigManager.getInstance();
        config.updateContext(client);

        if (config.getTargetMobIds().isEmpty()) {
            sendChatMessage(client, "§c[Bot - Hunt] قائمة الموبات المستهدفة فارغة! أضف أهدافاً أولاً مثل: §e/bot hunt target add animals");
            return;
        }

        List<HuntZone> activeZones = config.getActiveZones();
        HuntConfigManager.HuntMode resolvedMode = requestedMode;
        if (resolvedMode == null) {
            resolvedMode = !activeZones.isEmpty()
                ? HuntConfigManager.HuntMode.ZONE
                : HuntConfigManager.HuntMode.PATROL;
        }
        if (resolvedMode == HuntConfigManager.HuntMode.ZONE && activeZones.isEmpty()) {
            sendChatMessage(client, "§c[Bot - Hunt] لا توجد مناطق صيد مفعلة في هذا البُعد! أنشئ منطقة عبر /bot hunt area أو شغّل وضع الدورية: §b/bot hunt start patrol");
            return;
        }

        if (FarmBotController.getInstance().isFarming()) {
            FarmBotController.getInstance().stop(client);
        }
        if (BotFollowController.getInstance().isFollowing()) {
            BotFollowController.getInstance().stopFollowing(client);
        }
        FightBotController.getInstance().stopDefending(client);

        resetRuntimeState(client);
        this.running = true;
        this.activeMode = resolvedMode;
        this.homePos = client.player.blockPosition().immutable();
        this.lastContextSignature = buildContextSignature(client);
        this.killCount = 0;
        this.sessionStartMs = System.currentTimeMillis();
        this.sessionDepositedItems = 0;
        this.goalDepositedCount = 0;
        this.goalBaselineInventoryCount = config.hasLootGoal()
            ? countItemByCanonicalId(client.player, config.getGoalItemId())
            : 0;
        this.goalCompletedPendingDeposit = false;
        this.breedCount = 0;
        this.shearCount = 0;
        this.comboKillsWithoutCollect = 0;
        this.huntHotspots.clear();
        this.hotspotVisitCounter = 0;

        String goalTag = config.hasLootGoal()
            ? " §7| الهدف: §e" + config.getGoalTargetCount() + "× " + config.getGoalItemId().replace("minecraft:", "")
            : "";
        sendChatMessage(client, "§a[Bot - Hunt] تم تشغيل وضع تجميع وصيد الموبات (§e" + activeMode.getArabicName() + "§a)!"
            + " §7(الأهداف: §b" + config.getTargetMobIds().size() + "§7)" + goalTag);
        if (!BotGlobalManager.getInstance().isBotEnabled()) {
            sendChatMessage(client, "§e[Bot - Hunt] تنبيه: الوضع العام للمود متوقف حالياً (/bot mode off). فعّله عبر: §b/bot mode on");
        }
        BotGlobalManager.getInstance().clearUserControlPause();
    }

    /**
     * تعليق نشاط الصيد مؤقتاً عند تدخل المستخدم مع إبقاء الصيد مفعلاً للاستئناف بعد 10 ثوانٍ.
     */
    public void pauseForUserControl(Minecraft client) {
        if (!running) return;
        huntNavigator.reset(client);
        rangedHelper.reset(client);
        endermanHelper.reset();
        isEating = false;
        eatingTicks = 0;
        lastFoodLevel = -1;
        lockedTargetUUID = null;
        targetLockTicks = 0;
        lastAttackedTargetUUID = null;
        lastAttackedTargetPos = null;
        pendingDropWaitTicks = 0;
        currentPatrolWaypoint = null;
        patrolWaypointTicks = 0;
        waitCooldownTicks = 0;
        lootChestSession.reset();
        lootOpenCooldownTicks = 0;
        lootChestAimTicks = 0;
        clearCreeperFleeState();
    }

    private void clearCreeperFleeState() {
        fleeingCreeperUUID = null;
        creeperFleeStartPos = null;
        creeperFleeDir = null;
        creeperFleeTicks = 0;
    }

    public void stop(Minecraft client) {
        if (!running) {
            return;
        }
        running = false;
        resetRuntimeState(client);
        homePos = null;
        lastContextSignature = null;
        sendChatMessage(client, "§c[Bot - Hunt] تم إيقاف وضع تجميع وصيد الموبات وتحرير التحكم.");
    }

    private void resetRuntimeState(Minecraft client) {
        huntNavigator.reset(client);
        rangedHelper.reset(client);
        endermanHelper.reset();
        if (client != null && client.options != null) {
            BotEquipmentHelper.releaseMovementKeys(client);
            client.options.keyUse.setDown(false);
        }
        LocalPlayer player = client != null ? client.player : null;
        if (player != null && client.gameMode != null && player.isUsingItem()) {
            client.gameMode.releaseUsingItem(player);
            player.stopUsingItem();
        }

        currentStage = HuntStage.SEARCH_AND_HUNT;
        lockedTargetUUID = null;
        targetLockTicks = 0;
        lastAttackedTargetUUID = null;
        lastAttackedTargetPos = null;
        unreachableTargets.clear();
        selfDefenseAttackers.clear();
        lastKillCenter = null;
        lockedDrop = null;
        dropStuckTicks = 0;
        pendingDropWaitTicks = 0;
        ignoredDropResetTicks = 0;
        ignoredDropIds.clear();
        patrolSectorIndex = 0;
        zonePatrolIndex = 0;
        currentPatrolWaypoint = null;
        patrolWaypointTicks = 0;
        waitCooldownTicks = 0;
        visitedDepositChests.clear();
        lootChestSession.reset();
        targetDepositChestPos = null;
        depositTimeoutTicks = 0;
        lootOpenCooldownTicks = 0;
        lootChestAimTicks = 0;
        lootDepositKeptAmmoSlot = -1;
        totalLootMovedInCycle = 0;
        lootDepositRetryCooldownTicks = 0;
        fullChestWarned = false;
        isEating = false;
        eatingTicks = 0;
        lastFoodLevel = -1;
        hungryAlertCooldown = 0;
        armorCheckCooldown = 0;
        proactiveThreatScanCooldown = 0;
        arrowDefenseCooldown = 0;
        shieldSwapCooldown = 0;
        creeperJumpCooldown = 0;
        clearCreeperFleeState();
        nightTicks = 0;
        targetBedPos = null;
        bedAlertSent = false;
        recentlyBredAnimals.clear();
        recentlyShearedSheep.clear();
        breedInteractCooldown = 0;
        breedStageTicks = 0;
        critJumpWaitTicks = 0;
        rangedStrafeTicks = 0;
        retreatTicks = 0;
        retreatReason = null;
        comboKillsWithoutCollect = 0;
        goalCompletedPendingDeposit = false;
    }

    private String buildContextSignature(Minecraft client) {
        HuntConfigManager config = HuntConfigManager.getInstance();
        config.updateContext(client);
        return config.getCurrentWorldKey() + "|" + config.getCurrentDimensionId();
    }

    public void onTick(Minecraft client) {
        if (!running || client == null) return;
        if (client.isPaused()) {
            BotEquipmentHelper.releaseMovementKeys(client);
            return;
        }

        LocalPlayer player = client.player;
        ClientLevel level = client.level;
        MultiPlayerGameMode gameMode = client.gameMode;
        if (player == null || level == null || gameMode == null || player.isDeadOrDying()) {
            huntNavigator.reset(client);
            rangedHelper.reset(client);
            return;
        }

        String currentContextSig = buildContextSignature(client);
        if (lastContextSignature != null && !lastContextSignature.equals(currentContextSig)) {
            sendChatMessage(client, "§e[Bot - Hunt] تم تغيير العالم/البُعد؛ إيقاف وضع الصيد تلقائياً لحماية البوت.");
            stop(client);
            return;
        }
        lastContextSignature = currentContextSig;

        tickTimers();
        huntNavigator.tickCooldowns();
        endermanHelper.tickCooldowns();

        // 0. حراسة التنفس تحت الماء قبل أي حركة أو نوم
        if (player.isSleeping() && BotNavigator.isEyesInWater(level, player) && BotNavigator.getAirRatio(player) <= 0.60) {
            player.stopSleepInBed(true, true);
        }
        if (!player.isSleeping() && huntNavigator.handleUrgentWaterBreathing(client, player, level, gameMode)) {
            rangedHelper.reset(client, player, gameMode);
            return;
        }

        // إكمال دورة إغلاق بوابة الحظيرة/الباب خلف البوت لحماية الحيوانات من الخروج
        if (huntNavigator.isBusyClosingDoor()) {
            BlockPos closeGoal = lastKillCenter != null ? lastKillCenter : homePos;
            huntNavigator.navigateTo(
                client, player, level, gameMode,
                closeGoal != null ? Vec3.atCenterOf(closeGoal) : player.position(),
                false, 0.5, isEating, HUNT_ROTATION_SPEED, true, 1200,
                FarmPathfinder.PathOptions.COMBAT_FOLLOW, false, true, null
            );
            return;
        }

        // صيانة التوتم والدروع والدرع الاحتياطي
        boolean checkArmorNow = armorCheckCooldown <= 0 && !player.isUsingItem() && !rangedHelper.isUsingRanged();
        if (checkArmorNow) {
            armorCheckCooldown = 25;
        }
        boolean totemEmergency = BotEquipmentHelper.maintainCombatSurvivalGear(player, gameMode, checkArmorNow, true);
        checkHuntShieldDisabledAndSwap(player, gameMode);

        // المسح الاستباقي للوحوش المقتربة والمقذوفات القادمة والمهاجمين المباشرين
        Projectile incomingProj = scanProactiveThreats(level, player);

        // أولوية فورية للهروب التكتيكي من Creeper قبل أي مهمة أخرى
        if (fleeingCreeperUUID != null && tickHuntCreeperEscape(client, player, level, gameMode)) {
            return;
        }

        // 0.5 فحص اكتمال هدف الغنيمة بالكمية (Loot Goal / Quota)
        HuntConfigManager config = HuntConfigManager.getInstance();
        if (config.hasLootGoal() && !goalCompletedPendingDeposit
                && currentStage != HuntStage.DEPOSIT_LOOT
                && getGoalProgressCount(player) >= config.getGoalTargetCount()) {
            goalCompletedPendingDeposit = true;
            sendChatMessage(client, "§a[Bot - Hunt] تم تحقيق هدف الصيد بنجاح! (§e"
                + getGoalProgressCount(player) + "/" + config.getGoalTargetCount()
                + " §aمن §b" + config.getGoalItemId().replace("minecraft:", "")
                + "§a | القتلى: §e" + killCount + "§a)");
            if (hasAnyDepositableHuntLoot(player) && tryStartDepositCycle(client, player, level, config)) {
                return;
            }
            stop(client);
            return;
        }

        // معالجة مرحلة الانسحاب التكتيكي الآمن إن كانت نشطة أو لازمة
        if (currentStage == HuntStage.RETREAT) {
            handleRetreatStage(client, player, level, gameMode, config);
            return;
        }
        if (config.isAutoRetreat() && currentStage != HuntStage.DEPOSIT_LOOT && currentStage != HuntStage.SLEEP
                && shouldTriggerTacticalRetreat(player)) {
            startTacticalRetreat(client, player, gameMode);
            return;
        }

        // معالجة مرحلة النوم إن كانت نشطة (الاستيقاظ فوراً عند وجود مهاجم لحماية النفس)
        if (currentStage == HuntStage.SLEEP) {
            if (!selfDefenseAttackers.isEmpty()) {
                if (player.isSleeping()) {
                    player.stopSleepInBed(true, true);
                }
                targetBedPos = null;
                currentStage = HuntStage.SEARCH_AND_HUNT;
            } else {
                handleSleepStage(client, player, level, gameMode);
                return;
            }
        }

        // صد المقذوفات بالدرع استباقياً أثناء التجول أو التجميع (دون تعطيل الأكل أو الصندوق)
        if (arrowDefenseCooldown > 0 && incomingProj != null
                && !isEating && !rangedHelper.isUsingRanged()
                && currentStage != HuntStage.DEPOSIT_LOOT
                && currentStage != HuntStage.SEARCH_AND_HUNT
                && BotEquipmentHelper.isShieldReady(player)) {
            BotEquipmentHelper.smoothLookAt(player, incomingProj.getX(), incomingProj.getY(), incomingProj.getZ(), 72.0f);
            BotCombatManager.raiseShield(client, player, gameMode);
        } else if (arrowDefenseCooldown <= 0 && !isEating && currentStage != HuntStage.SEARCH_AND_HUNT
                && player.isUsingItem() && player.getUsedItemHand() == InteractionHand.OFF_HAND
                && player.getUseItem().is(Items.SHIELD)) {
            BotCombatManager.releaseShield(client, player, gameMode);
        }

        // مراقبة الليل للاستيقاظ أو التوجه للنوم حسب إعدادات القائمة
        boolean isNight = FarmAreaManager.isBedDimensionSupported(level) && (level.isThundering() || level.getSkyDarken() >= 4);
        if (isNight && shouldSleepAtNight(config)) {
            nightTicks++;
            if (nightTicks >= 400 && currentStage != HuntStage.DEPOSIT_LOOT && currentStage != HuntStage.COLLECT_DROPS
                    && selfDefenseAttackers.isEmpty()) {
                currentStage = HuntStage.SLEEP;
                BotCombatManager.releaseShield(client, player, gameMode);
                rangedHelper.reset(client, player, gameMode);
                huntNavigator.reset(client);
                return;
            }
        } else {
            nightTicks = 0;
            bedAlertSent = false;
        }

        // معالجة مرحلة تفريغ الغنائم في الصندوق
        if (currentStage == HuntStage.DEPOSIT_LOOT) {
            handleDepositLootStage(client, player, level, gameMode, config);
            return;
        }

        // فحص امتلاء الحقيبة للتوجه للصندوق
        if (lootDepositRetryCooldownTicks <= 0 && isInventoryFull(player) && currentStage != HuntStage.COLLECT_DROPS && selfDefenseAttackers.isEmpty()) {
            if (tryStartDepositCycle(client, player, level, config)) {
                return;
            }
        }

        // تناول الطعام عند الحاجة (يتوقف مؤقتاً عند وجود خطر ملاصق والصحة ليست حرجة حتى يقاتل/يصد أولاً)
        if (!totemEmergency && currentStage != HuntStage.DEPOSIT_LOOT && !rangedHelper.isUsingRanged()) {
            if (hasImminentCloseDanger(player, level) && player.getHealth() > 7.5f && player.getFoodData().getFoodLevel() > 6) {
                stopHuntingEating(client, player, gameMode);
            } else if (handleHuntingEating(client, player, gameMode)) {
                return;
            }
        }

        // استقرار سريع بين الدورات
        if (waitCooldownTicks > 0) {
            waitCooldownTicks--;
            BotNavigator.maintainWaterBuoyancy(client, player, level, null);
            return;
        }

        // تنفيذ المرحلة الحالية للصيد
        switch (currentStage) {
            case BREED_AND_SHEAR -> handleBreedAndShearStage(client, player, level, gameMode, config);
            case COLLECT_DROPS -> handleCollectDropsStage(client, player, level, config);
            case PATROL_SWEEP -> handlePatrolSweepStage(client, player, level, gameMode, config);
            default -> handleSearchAndHuntStage(client, player, level, gameMode, config);
        }
    }

    private void tickTimers() {
        if (targetLockTicks > 0) targetLockTicks--;
        if (armorCheckCooldown > 0) armorCheckCooldown--;
        if (hungryAlertCooldown > 0) hungryAlertCooldown--;
        if (proactiveThreatScanCooldown > 0) proactiveThreatScanCooldown--;
        if (arrowDefenseCooldown > 0) arrowDefenseCooldown--;
        if (shieldSwapCooldown > 0) shieldSwapCooldown--;
        if (creeperJumpCooldown > 0) creeperJumpCooldown--;
        if (lootOpenCooldownTicks > 0) lootOpenCooldownTicks--;
        if (lootDepositRetryCooldownTicks > 0) lootDepositRetryCooldownTicks--;
        if (breedInteractCooldown > 0) breedInteractCooldown--;
        if (critJumpWaitTicks > 0) critJumpWaitTicks--;
        ignoredDropResetTicks++;
        if (ignoredDropResetTicks >= 600) {
            ignoredDropResetTicks = 0;
            ignoredDropIds.clear();
        }
        decrementExpiringMap(unreachableTargets);
        decrementExpiringMap(selfDefenseAttackers);
        decrementExpiringMap(recentlyBredAnimals);
        decrementExpiringMap(recentlyShearedSheep);
    }

    private static void decrementExpiringMap(Map<UUID, Integer> map) {
        var it = map.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            int next = entry.getValue() - 1;
            if (next <= 0) {
                it.remove();
            } else {
                entry.setValue(next);
            }
        }
    }

    private Projectile scanProactiveThreats(ClientLevel level, LocalPlayer player) {
        if (player.hurtTime > 0 && player.getLastHurtByMob() != null) {
            LivingEntity attacker = player.getLastHurtByMob();
            if (attacker != player && attacker.isAlive() && !attacker.isRemoved() && !isFriendlyProtected(attacker)) {
                selfDefenseAttackers.put(attacker.getUUID(), 300);
            }
        }

        Projectile incomingProj = BotCombatManager.findIncomingProjectile(level, player, null);
        if (incomingProj != null) {
            arrowDefenseCooldown = 14;
            if (incomingProj.getOwner() instanceof LivingEntity shooter && shooter != player
                    && shooter.isAlive() && !shooter.isRemoved() && !isFriendlyProtected(shooter)) {
                selfDefenseAttackers.put(shooter.getUUID(), 300);
            }
        }

        if (proactiveThreatScanCooldown <= 0 || player.getHealth() <= 12.0f) {
            proactiveThreatScanCooldown = 8;
            AABB scanBox = player.getBoundingBox().inflate(12.0, 5.0, 12.0);
            for (LivingEntity candidate : level.getEntitiesOfClass(LivingEntity.class, scanBox)) {
                if (candidate == player || !candidate.isAlive() || candidate.isRemoved() || candidate.isDeadOrDying()) {
                    continue;
                }
                if (isFriendlyProtected(candidate) || !player.hasLineOfSight(candidate)) {
                    continue;
                }
                if (candidate instanceof NeutralMob) {
                    if (BotCombatManager.isNeutralMobActivelyHostile(candidate, player, null) && player.distanceTo(candidate) <= 10.0) {
                        selfDefenseAttackers.put(candidate.getUUID(), 240);
                    }
                    continue;
                }
                double dist = player.distanceTo(candidate);
                if (candidate instanceof Creeper && dist <= 8.5) {
                    selfDefenseAttackers.put(candidate.getUUID(), 240);
                } else if (candidate instanceof Monster || candidate instanceof Enemy) {
                    boolean aggressive = (candidate instanceof Mob mob && (mob.isAggressive() || mob.getTarget() == player));
                    if ((aggressive && dist <= 12.0) || dist <= 6.5) {
                        selfDefenseAttackers.put(candidate.getUUID(), 240);
                    }
                }
            }
        }
        return incomingProj;
    }

    private void checkHuntShieldDisabledAndSwap(LocalPlayer player, MultiPlayerGameMode gameMode) {
        if (shieldSwapCooldown > 0) return;
        ItemStack offhand = player.getOffhandItem();
        boolean shieldDisabled = offhand.is(Items.SHIELD) && player.getCooldowns().isOnCooldown(offhand);
        boolean lowDurability = BotEquipmentHelper.isOffhandShieldLowDurability(player);
        if (!shieldDisabled && !lowDurability) return;

        shieldSwapCooldown = 20;
        BotEquipmentHelper.swapBackupShieldToOffhand(player, gameMode, true, true);
    }

    private boolean hasImminentCloseDanger(LocalPlayer player, ClientLevel level) {
        for (UUID uuid : selfDefenseAttackers.keySet()) {
            LivingEntity attacker = findEntityByUuid(level, player, uuid, 8.0);
            if (attacker != null && attacker.isAlive() && !attacker.isRemoved() && !attacker.isDeadOrDying()
                    && player.distanceTo(attacker) <= 4.2 && player.hasLineOfSight(attacker)) {
                return true;
            }
        }
        return false;
    }

    private void startCreeperEscape(ClientLevel level, LocalPlayer player, Creeper creeper) {
        if (level == null || player == null || creeper == null) return;
        if (BotContainerHelper.hasOpenContainer(player)) {
            BotGlobalManager.getInstance().notifyBotContainerInteraction();
            player.closeContainer();
            lootChestSession.reset();
        }
        fleeingCreeperUUID = creeper.getUUID();
        creeperFleeStartPos = player.position();
        creeperFleeDir = BotFollowController.calculateCreeperEscapeDirection(level, player, creeper.position());
        creeperFleeTicks = 1;
        rangedHelper.reset(Minecraft.getInstance(), player, Minecraft.getInstance().gameMode);
        huntNavigator.clearPathOnly();
    }

    private boolean tickHuntCreeperEscape(Minecraft client, LocalPlayer player, ClientLevel level, MultiPlayerGameMode gameMode) {
        if (fleeingCreeperUUID == null) return false;
        LivingEntity e = findEntityByUuid(level, player, fleeingCreeperUUID, 20.0);
        if (!(e instanceof Creeper creeper) || !creeper.isAlive() || creeper.isRemoved() || creeper.isDeadOrDying() || creeper.getHealth() <= 0) {
            clearCreeperFleeState();
            BotEquipmentHelper.releaseMovementKeys(client);
            return false;
        }

        double distToCreeper = player.distanceTo(creeper);
        double fledDist = creeperFleeStartPos != null ? player.position().distanceTo(creeperFleeStartPos) : 0.0;
        double targetSafeDist = activeMode == HuntConfigManager.HuntMode.SPOT ? 8.0 : 11.5;

        if ((fledDist >= 10.0 && creeper.getSwellDir() <= 0) || distToCreeper >= targetSafeDist || creeperFleeTicks > 40) {
            clearCreeperFleeState();
            BotEquipmentHelper.releaseMovementKeys(client);
            BotNavigator.maintainWaterBuoyancy(client, player, level, creeper);
            return false;
        }

        BotCombatManager.releaseShield(client, player, gameMode);
        creeperFleeTicks++;
        if (creeperFleeDir == null
                || creeperFleeTicks % 5 == 0
                || player.horizontalCollision
                || BotNavigator.isHazardOrDropAhead(level, player, creeperFleeDir.x, creeperFleeDir.z)) {
            creeperFleeDir = BotFollowController.calculateCreeperEscapeDirection(level, player, creeper.position());
        }

        float runYaw = (float) (Math.atan2(creeperFleeDir.z, creeperFleeDir.x) * 180.0 / Math.PI) - 90.0f;
        player.setYRot(runYaw);
        player.yHeadRot = runYaw;
        player.yBodyRot = runYaw;
        player.setXRot(0.0f);

        boolean inWater = BotNavigator.isEntityInWater(level, player);
        boolean pathSafeAhead = !BotNavigator.isHazardOrDropAhead(level, player, creeperFleeDir.x, creeperFleeDir.z);
        client.options.keyShift.setDown(false);
        client.options.keyUp.setDown(pathSafeAhead);
        client.options.keyDown.setDown(false);
        client.options.keyLeft.setDown(false);
        client.options.keyRight.setDown(false);
        client.options.keySprint.setDown(pathSafeAhead && !inWater);
        player.setSprinting(pathSafeAhead && !inWater);

        if (pathSafeAhead && player.onGround() && creeperJumpCooldown <= 0
                && BotNavigator.isSafeToJumpAhead(level, player, creeperFleeDir.x, creeperFleeDir.z)) {
            client.options.keyJump.setDown(true);
            creeperJumpCooldown = 8;
        } else {
            BotNavigator.releaseJumpOrMaintainWaterBuoyancy(client, player, level, null);
        }
        return true;
    }

    private boolean isFriendlyProtected(LivingEntity entity) {
        if (entity == null) return true;
        if (entity instanceof Player p) {
            return BotFriendManager.getInstance().isFriend(p)
                || BotFollowController.getInstance().isFollowingPlayer(p);
        }
        if (entity instanceof net.minecraft.world.entity.decoration.ArmorStand) return true;
        if (HuntConfigManager.getInstance().isProtectNamedAndTamed()) {
            if (entity.hasCustomName()) return true;
            if (entity instanceof TamableAnimal tamed && tamed.isTame()) return true;
        }
        return false;
    }

    private boolean shouldSleepAtNight(HuntConfigManager config) {
        return switch (config.getNightBehavior()) {
            case SLEEP -> true;
            case STAY_AWAKE -> false;
            case AUTO -> !config.hasNightMonsterTargets();
        };
    }

    // =========================================================================
    // 1. البحث عن الهدف الموزون والصيد والقتال
    // =========================================================================

    private void handleSearchAndHuntStage(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            HuntConfigManager config) {
        if (tryTransitionToPendingKillDrops(client, player, level, gameMode, config)) {
            return;
        }

        LivingEntity target = findBestTarget(player, level, config);
        if (target == null) {
            rangedHelper.reset(client, player, gameMode);
            lockedTargetUUID = null;

            // قبل التجول أو الانتظار: التقط أي دروب متناثرة قريبة
            ItemEntity nearbyDrop = findNearestDrop(player, level, config);
            if (nearbyDrop != null) {
                lockedDrop = nearbyDrop;
                dropStuckTicks = 0;
                pendingDropWaitTicks = 6;
                currentStage = HuntStage.COLLECT_DROPS;
                return;
            }

            // في وضع ZONE: تنفيذ التكاثر والجز التلقائي للحظائر عند عدم وجود أهداف للذبح حالياً
            if (activeMode == HuntConfigManager.HuntMode.ZONE
                    && !config.getActiveZones().isEmpty()
                    && hasPendingBreedOrShearTask(player, level, config)) {
                currentStage = HuntStage.BREED_AND_SHEAR;
                breedStageTicks = 0;
                return;
            }

            if (activeMode == HuntConfigManager.HuntMode.PATROL
                    || (activeMode == HuntConfigManager.HuntMode.ZONE && !config.getActiveZones().isEmpty())) {
                currentStage = HuntStage.PATROL_SWEEP;
                patrolWaypointTicks = 0;
                return;
            }

            if (activeMode == HuntConfigManager.HuntMode.SPOT && homePos != null
                    && player.distanceToSqr(homePos.getX() + 0.5, homePos.getY(), homePos.getZ() + 0.5) > 2.0 * 2.0) {
                huntNavigator.navigateTo(
                    client, player, level, gameMode, Vec3.atCenterOf(homePos),
                    false, 1.0, false, HUNT_ROTATION_SPEED, true, 1200,
                    FarmPathfinder.PathOptions.COMBAT_FOLLOW, false, true, null
                );
                return;
            }

            huntNavigator.clearPathOnly();
            BotEquipmentHelper.releaseMovementKeys(client);
            BotNavigator.maintainWaterBuoyancy(client, player, level, null);
            waitCooldownTicks = 10;
            return;
        }

        executeHuntEngagement(client, player, level, gameMode, config, target);
    }

    private boolean tryTransitionToPendingKillDrops(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            HuntConfigManager config) {
        if (lastAttackedTargetUUID == null) {
            return false;
        }
        LivingEntity attacked = findEntityByUuid(level, player, lastAttackedTargetUUID, 48.0);
        if (attacked != null && attacked.isAlive() && !attacked.isRemoved() && !attacked.isDeadOrDying() && attacked.getHealth() > 0) {
            return false;
        }
        BlockPos killPos = attacked != null
            ? attacked.blockPosition()
            : (lastAttackedTargetPos != null ? lastAttackedTargetPos : player.blockPosition());
        killCount++;
        lastKillCenter = killPos;
        recordHuntHotspot(killPos);
        unreachableTargets.remove(lastAttackedTargetUUID);
        selfDefenseAttackers.remove(lastAttackedTargetUUID);
        if (lockedTargetUUID != null && lockedTargetUUID.equals(lastAttackedTargetUUID)) {
            lockedTargetUUID = null;
            targetLockTicks = 0;
        }
        lastAttackedTargetUUID = null;
        lastAttackedTargetPos = null;
        rangedHelper.reset(client, player, gameMode);

        // الصيد المتتابع (Combo Hunting): إذا كان هناك هدف آخر قريب جداً (< 7.5 بلوكات) نكمل الصيد ثم نجمع كل الغنائم دفعة واحدة
        if (!isInventoryFull(player) && comboKillsWithoutCollect < 3 && hasNearbyComboTarget(player, level, config, 7.5)) {
            comboKillsWithoutCollect++;
            return false;
        }
        comboKillsWithoutCollect = 0;
        currentStage = HuntStage.COLLECT_DROPS;
        pendingDropWaitTicks = 30;
        dropStuckTicks = 0;
        lockedDrop = null;
        return true;
    }

    private LivingEntity findBestTarget(LocalPlayer player, ClientLevel level, HuntConfigManager config) {
        List<HuntZone> activeZones = config.getActiveZones();
        if (activeMode == HuntConfigManager.HuntMode.ZONE && activeZones.isEmpty()) {
            return null;
        }

        Map<String, Map<EntityType<?>, Integer>> zoneAdultCounts = activeMode == HuntConfigManager.HuntMode.ZONE
            ? countAdultsPerZone(level, activeZones)
            : Map.of();

        double maxSearchRadius;
        if (activeMode == HuntConfigManager.HuntMode.ZONE) {
            double maxZoneDist = 64.0;
            for (HuntZone z : activeZones) {
                BlockPos c = z.getCenterPos();
                double d = Math.sqrt(player.distanceToSqr(c.getX() + 0.5, player.getY(), c.getZ() + 0.5)) + 24.0;
                if (d > maxZoneDist) {
                    maxZoneDist = d;
                }
            }
            maxSearchRadius = Math.min(128.0, maxZoneDist);
        } else if (activeMode == HuntConfigManager.HuntMode.PATROL) {
            maxSearchRadius = config.getPatrolRadius();
        } else {
            maxSearchRadius = 10.0;
        }

        // 0. أولوية قصوى للدفاع عن النفس: أي مهاجم نشط يتقدم على الحيوانات وعلى الحلقات المتدرجة
        LivingEntity urgentDefense = selectUrgentSelfDefenseTarget(player, level);
        if (urgentDefense != null) {
            lockedTargetUUID = urgentDefense.getUUID();
            targetLockTicks = 25;
            return urgentDefense;
        }

        // 1. فحص الهدف المثبت حالياً أولاً لمنع التشتت
        if (lockedTargetUUID != null && targetLockTicks > 0) {
            LivingEntity current = findEntityByUuid(level, player, lockedTargetUUID, maxSearchRadius + 8.0);
            if (isValidHuntCandidate(player, current, config, activeZones, zoneAdultCounts, maxSearchRadius)) {
                return current;
            }
            lockedTargetUUID = null;
        }

        // 2. مسح الكيانات بنظام الموجات الثلاث (<= 14 ثم <= 32 ثم <= maxSearchRadius)
        double[] rings = {14.0, 32.0, Math.max(32.0, maxSearchRadius)};
        AABB scanBox = player.getBoundingBox().inflate(maxSearchRadius + 4.0);
        List<LivingEntity> pool = level.getEntitiesOfClass(LivingEntity.class, scanBox);

        for (double ringRadius : rings) {
            LivingEntity bestInRing = null;
            double bestScore = Double.MAX_VALUE;

            for (LivingEntity candidate : pool) {
                if (!isValidHuntCandidate(player, candidate, config, activeZones, zoneAdultCounts, maxSearchRadius)) {
                    continue;
                }
                double dx = candidate.getX() - player.getX();
                double dz = candidate.getZ() - player.getZ();
                double distXZ = Math.sqrt(dx * dx + dz * dz);
                if (distXZ > ringRadius) {
                    continue;
                }

                double dy = Math.abs(candidate.getY() - player.getY());
                boolean selfDefense = selfDefenseAttackers.containsKey(candidate.getUUID());
                boolean hasLos = player.hasLineOfSight(candidate);

                double score = distXZ + (dy * 3.0) + (hasLos ? 0.0 : 8.0) - (selfDefense ? 10.0 : 0.0);
                if (score < bestScore) {
                    bestScore = score;
                    bestInRing = candidate;
                }
            }

            if (bestInRing != null) {
                lockedTargetUUID = bestInRing.getUUID();
                targetLockTicks = 40;
                return bestInRing;
            }
        }

        return null;
    }

    private LivingEntity selectUrgentSelfDefenseTarget(LocalPlayer player, ClientLevel level) {
        if (selfDefenseAttackers.isEmpty()) return null;
        LivingEntity best = null;
        double bestScore = Double.MAX_VALUE;
        for (UUID uuid : selfDefenseAttackers.keySet()) {
            LivingEntity attacker = findEntityByUuid(level, player, uuid, 22.0);
            if (attacker == null || attacker == player || !attacker.isAlive() || attacker.isRemoved() || attacker.isDeadOrDying()) {
                continue;
            }
            if (isFriendlyProtected(attacker)) continue;
            if (unreachableTargets.containsKey(uuid)
                    && !(BotEquipmentHelper.getEyeToHitboxDistance(player, attacker) <= 2.95 && player.hasLineOfSight(attacker))
                    && !(BotEquipmentHelper.hasUsableRangedWeapon(player) && player.hasLineOfSight(attacker))) {
                continue;
            }
            double distXZ = Math.sqrt(Math.pow(attacker.getX() - player.getX(), 2) + Math.pow(attacker.getZ() - player.getZ(), 2));
            double dy = Math.abs(attacker.getY() - player.getY());
            boolean hasLos = player.hasLineOfSight(attacker);
            double score = distXZ + dy * 2.5 + (hasLos ? 0.0 : 14.0) - (attacker instanceof Creeper ? 15.0 : 0.0);
            if (score < bestScore) {
                bestScore = score;
                best = attacker;
            }
        }
        return best;
    }

    private Map<String, Map<EntityType<?>, Integer>> countAdultsPerZone(ClientLevel level, List<HuntZone> activeZones) {
        Map<String, Map<EntityType<?>, Integer>> counts = new HashMap<>();
        for (HuntZone zone : activeZones) {
            AABB box = new AABB(
                zone.getMinPos().getX(), zone.getMinPos().getY(), zone.getMinPos().getZ(),
                zone.getMaxPos().getX() + 1.0, zone.getMaxPos().getY() + 1.0, zone.getMaxPos().getZ() + 1.0
            );
            Map<EntityType<?>, Integer> typeMap = new HashMap<>();
            for (LivingEntity entity : level.getEntitiesOfClass(LivingEntity.class, box)) {
                if (entity.isAlive() && !entity.isRemoved() && !entity.isBaby() && zone.contains(entity.blockPosition())) {
                    typeMap.merge(entity.getType(), 1, Integer::sum);
                }
            }
            counts.put(zone.getName(), typeMap);
        }
        return counts;
    }

    private boolean isValidHuntCandidate(
            LocalPlayer player,
            LivingEntity entity,
            HuntConfigManager config,
            List<HuntZone> activeZones,
            Map<String, Map<EntityType<?>, Integer>> zoneAdultCounts,
            double maxSearchRadius) {
        if (entity == null || entity == player || !entity.isAlive() || entity.isRemoved() || entity.isDeadOrDying()) {
            return false;
        }
        if (isFriendlyProtected(entity)) {
            return false;
        }

        boolean selfDefense = selfDefenseAttackers.containsKey(entity.getUUID());
        if (!selfDefense && !config.isTargetedMob(entity)) {
            return false;
        }
        if (!selfDefense && config.isSkipBabies() && entity.isBaby()) {
            return false;
        }

        if (unreachableTargets.containsKey(entity.getUUID())
                && !(BotEquipmentHelper.getEyeToHitboxDistance(player, entity) <= 2.95 && player.hasLineOfSight(entity))) {
            return false;
        }

        if (activeMode == HuntConfigManager.HuntMode.ZONE) {
            HuntZone containingZone = null;
            for (HuntZone z : activeZones) {
                if (z.contains(entity.blockPosition())) {
                    containingZone = z;
                    break;
                }
            }
            if (containingZone == null && !selfDefense) {
                return false;
            }
            if (containingZone != null && !selfDefense && config.getMinKeepInZones() > 0 && isProtectedBreedingAnimal(entity)) {
                int adultCount = zoneAdultCounts.getOrDefault(containingZone.getName(), Map.of())
                    .getOrDefault(entity.getType(), 0);
                if (adultCount <= config.getMinKeepInZones()) {
                    return false;
                }
            }
        } else if (activeMode == HuntConfigManager.HuntMode.PATROL) {
            BlockPos anchor = homePos != null ? homePos : player.blockPosition();
            double dx = entity.getX() - (anchor.getX() + 0.5);
            double dz = entity.getZ() - (anchor.getZ() + 0.5);
            double dy = Math.abs(entity.getY() - anchor.getY());
            if (!selfDefense && (dx * dx + dz * dz > maxSearchRadius * maxSearchRadius || dy > 24.0)) {
                return false;
            }
        } else if (activeMode == HuntConfigManager.HuntMode.SPOT) {
            BlockPos anchor = homePos != null ? homePos : player.blockPosition();
            double distFromSpot = entity.distanceToSqr(anchor.getX() + 0.5, anchor.getY(), anchor.getZ() + 0.5);
            if (!selfDefense && distFromSpot > 10.0 * 10.0) {
                return false;
            }
            if (!selfDefense && BotEquipmentHelper.getEyeToHitboxDistance(player, entity) > 3.2
                    && !(BotEquipmentHelper.hasUsableRangedWeapon(player) && player.hasLineOfSight(entity))) {
                return false;
            }
        }

        return true;
    }

    private static boolean isProtectedBreedingAnimal(LivingEntity entity) {
        return entity instanceof Animal
            || entity.getType().getCategory() == net.minecraft.world.entity.MobCategory.CREATURE;
    }

    private void executeHuntEngagement(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            HuntConfigManager config,
            LivingEntity target) {
        double distToTarget = player.distanceTo(target);
        double eyeDist = BotEquipmentHelper.getEyeToHitboxDistance(player, target);
        boolean inMeleeReach = eyeDist <= 2.95 && distToTarget <= 3.6;

        // 1. استخدام السلاح بعيد المدى فقط للوحوش المعادية البعيدة أو في وضع SPOT أو عند تعذر الوصول البري،
        // مع منع القوس تماماً ضد Enderman لأنه يتفادى المقذوفات، وتفضيل القتال القريب للحيوانات لاكتساب Looting
        boolean isSelfDefense = selfDefenseAttackers.containsKey(target.getUUID());
        boolean unreachableMelee = unreachableTargets.containsKey(target.getUUID());
        boolean incomingProj = arrowDefenseCooldown > 0;
        boolean isEnderman = EndermanCombatHelper.isEnderman(target);
        if (isEnderman) {
            boolean waterEmergency = player.getHealth() <= 10.5f
                || EndermanCombatHelper.countNearbyEndermen(level, player, 6.0) >= 2;
            if (endermanHelper.tickSafeWaterShield(client, player, level, gameMode, waterEmergency)) {
                return;
            }
            if (!inMeleeReach && !endermanHelper.hasActiveWaterShield() && endermanHelper.tryAggroPull(player, target)) {
                return;
            }
        } else if (endermanHelper.hasActiveWaterShield()) {
            if (endermanHelper.pickupActiveWaterIfAny(client, player, level, gameMode)) {
                return;
            }
        }
        boolean preferRanged = !isEnderman && (activeMode == HuntConfigManager.HuntMode.SPOT
            || unreachableMelee
            || (target instanceof Creeper && distToTarget >= 5.0)
            || ((target instanceof Monster || isSelfDefense) && distToTarget >= 5.5));
        if (!inMeleeReach && preferRanged) {
            RangedCombatHelper.RangedStatus rangedStatus = rangedHelper.tickRangedAttack(
                client, player, level, gameMode, target, null, incomingProj, unreachableMelee
            );
            if (rangedStatus == RangedCombatHelper.RangedStatus.CHARGING
                    || rangedStatus == RangedCombatHelper.RangedStatus.FIRED) {
                huntNavigator.clearPathOnly();
                if (rangedStatus == RangedCombatHelper.RangedStatus.FIRED) {
                    lastAttackedTargetUUID = target.getUUID();
                    lastAttackedTargetPos = target.blockPosition();
                }
                checkHuntTargetDefeated(client, player, level, gameMode, target);
                return;
            }
            if (rangedStatus == RangedCombatHelper.RangedStatus.YIELD_FOR_SHIELD) {
                BotCombatManager.raiseShield(client, player, gameMode);
                return;
            }
        } else {
            rangedHelper.reset(client, player, gameMode);
        }

        // 2. تجهيز السلاح القريب المناسب (الأقوى + تبديل تلقائي لسيف Looting في الضربة القاتلة)
        boolean useSword = selectHuntMeleeWeapon(player, level, gameMode, config, target);

        if (inMeleeReach) {
            huntNavigator.clearPathOnly();
            boolean isFleeingAnimal = target instanceof Animal && target.getDeltaMovement().horizontalDistanceSqr() > 0.008;
            if (!isFleeingAnimal) {
                BotEquipmentHelper.releaseMovementKeys(client);
            } else {
                // مطاردة مستمرة للحيوانات الهاربة دون التوقف لحظة الضربة
                client.options.keyUp.setDown(distToTarget > 1.8);
                client.options.keySprint.setDown(distToTarget > 2.2 && !BotNavigator.isEntityInWater(level, player));
                player.setSprinting(distToTarget > 2.2 && !BotNavigator.isEntityInWater(level, player));
            }

            // النظر لجذع/قدمي Enderman لتجنب استثارة غيره من حوله
            double aimY = isEnderman ? (target.getY() + 0.85) : (target.getEyeY() - 0.15);
            BotEquipmentHelper.smoothLookAt(player, target.getX(), aimY, target.getZ(), 48.0f);
            BotNavigator.maintainWaterBuoyancy(client, player, level, target);

            float charge = player.getAttackStrengthScale(0.0f);
            float reqCharge = useSword ? 0.85f : 0.90f;

            // هروب فوري من Creeper منتفخ قريب جداً قبل الانفجار
            if (target instanceof Creeper swellingCreeper && swellingCreeper.getSwellDir() > 0 && distToTarget <= 3.8 && charge < reqCharge) {
                startCreeperEscape(level, player, swellingCreeper);
                return;
            }

            // ضربات حرجة ذكية (Smart Critical Hits): قفز محسوب والضرب أثناء الهبوط (+50% ضرر)
            boolean inWater = BotNavigator.isEntityInWater(level, player);
            boolean canTryCrit = config.isSmartCrits()
                && !inWater
                && !(target instanceof Creeper)
                && !isFleeingAnimal
                && player.getHealth() > 10.0f
                && BotNavigator.isCeilingClear(level, player.blockPosition());
            boolean isFallingCritWindow = !player.onGround() && player.getDeltaMovement().y < -0.04;

            if (canTryCrit && player.onGround() && charge >= 0.72f && critJumpWaitTicks <= 0) {
                BotCombatManager.releaseShield(client, player, gameMode);
                client.options.keyJump.setDown(true);
                critJumpWaitTicks = 12;
                return;
            }
            if (canTryCrit && !player.onGround() && !isFallingCritWindow && critJumpWaitTicks > 3) {
                // انتظار لحظة بدء الهبوط لتسجيل ضربة حرجة كاملة
                client.options.keyJump.setDown(false);
                return;
            }

            if (charge >= reqCharge) {
                BotCombatManager.releaseShield(client, player, gameMode);
                // Sprint-Knockback عند أول ضربة لـ Creeper لإبعاده مسافة أمان
                if (target instanceof Creeper && !inWater && distToTarget > 1.8) {
                    player.setSprinting(true);
                }
                gameMode.attack(player, target);
                player.swing(InteractionHand.MAIN_HAND);
                critJumpWaitTicks = 0;
                lastKillCenter = target.blockPosition();
                lastAttackedTargetUUID = target.getUUID();
                lastAttackedTargetPos = target.blockPosition();

                if (target instanceof Creeper creeper
                        && creeper.isAlive() && !creeper.isRemoved() && !creeper.isDeadOrDying() && creeper.getHealth() > 0
                        && (activeMode != HuntConfigManager.HuntMode.SPOT || creeper.getSwellDir() > 0)) {
                    startCreeperEscape(level, player, creeper);
                }

                checkHuntTargetDefeated(client, player, level, gameMode, target);
            } else if ((target instanceof Monster || isSelfDefense) && !(target instanceof Creeper)
                    && BotEquipmentHelper.isShieldReady(player)
                    && (player.getHealth() < 10.0f || distToTarget <= 2.4 || arrowDefenseCooldown > 0)) {
                BotCombatManager.raiseShield(client, player, gameMode);
            } else {
                BotCombatManager.releaseShield(client, player, gameMode);
            }
            return;
        }

        if (arrowDefenseCooldown > 0 && BotEquipmentHelper.isShieldReady(player)) {
            BotCombatManager.raiseShield(client, player, gameMode);
        } else {
            BotCombatManager.releaseShield(client, player, gameMode);
        }

        // 3. في وضع SPOT الثابت لا نطارد أهدافاً بعيدة مشياً
        if (activeMode == HuntConfigManager.HuntMode.SPOT) {
            BotEquipmentHelper.releaseMovementKeys(client);
            BotNavigator.maintainWaterBuoyancy(client, player, level, target);
            return;
        }

        // 4. التحرك نحو الهدف (مع مطاردة تنبؤية للحيوانات الهاربة ومناورة جانبية ضد الرماة)
        Vec3 pursuitDest = target.position();
        if (target instanceof Animal && target.getDeltaMovement().horizontalDistanceSqr() > 0.01) {
            Vec3 lead = target.position().add(target.getDeltaMovement().x * 4.5, 0.0, target.getDeltaMovement().z * 4.5);
            if (!BotNavigator.isHazardOrDropAhead(level, player, lead.x - player.getX(), lead.z - player.getZ())) {
                pursuitDest = lead;
            }
        }

        BotNavigator.NavResult navRes = huntNavigator.navigateTo(
            client, player, level, gameMode, pursuitDest, true, 1.55,
            false, HUNT_ROTATION_SPEED, !isEnderman, 4500,
            FarmPathfinder.PathOptions.COMBAT_FOLLOW, false, true, null
        );
        if (isEnderman) {
            BotEquipmentHelper.smoothLookAt(player, target.getX(), target.getY() + 0.85, target.getZ(), HUNT_ROTATION_SPEED);
        } else if (navRes == BotNavigator.NavResult.MOVING
                && isRangedHostileMob(target)
                && distToTarget >= 4.0 && distToTarget <= 14.0
                && player.hasLineOfSight(target)
                && !BotNavigator.isEntityInWater(level, player)) {
            // مناورة جانبية آمنة (Strafe) أثناء الاقتراب من الرماة لتفادي الأسهم والنار
            rangedStrafeTicks++;
            if (rangedStrafeTicks > 14) {
                rangedStrafeRight = !rangedStrafeRight;
                rangedStrafeTicks = 0;
            }
            double lookRad = Math.toRadians(player.getYRot());
            double rightX = -Math.cos(lookRad);
            double rightZ = -Math.sin(lookRad);
            double sideX = rangedStrafeRight ? rightX : -rightX;
            double sideZ = rangedStrafeRight ? rightZ : -rightZ;
            if (!BotNavigator.isHazardOrDropAhead(level, player, sideX, sideZ)) {
                client.options.keyRight.setDown(rangedStrafeRight);
                client.options.keyLeft.setDown(!rangedStrafeRight);
            }
        }
        if (navRes == BotNavigator.NavResult.BLOCKED_UNREACHABLE) {
            if (!isEnderman) {
                RangedCombatHelper.RangedStatus fallbackRanged = rangedHelper.tickRangedAttack(
                    client, player, level, gameMode, target, null, incomingProj, true
                );
                if (fallbackRanged == RangedCombatHelper.RangedStatus.CHARGING
                        || fallbackRanged == RangedCombatHelper.RangedStatus.FIRED) {
                    huntNavigator.clearPathOnly();
                    if (fallbackRanged == RangedCombatHelper.RangedStatus.FIRED) {
                        lastAttackedTargetUUID = target.getUUID();
                        lastAttackedTargetPos = target.blockPosition();
                    }
                    return;
                }
                if (fallbackRanged == RangedCombatHelper.RangedStatus.YIELD_FOR_SHIELD) {
                    BotCombatManager.raiseShield(client, player, gameMode);
                    return;
                }
            }
            unreachableTargets.put(target.getUUID(), 45);
            if (target.getUUID().equals(lastAttackedTargetUUID)) {
                lastAttackedTargetUUID = null;
                lastAttackedTargetPos = null;
            }
            lockedTargetUUID = null;
            targetLockTicks = 0;
            huntNavigator.clearPathOnly();
        }
    }

    private boolean selectHuntMeleeWeapon(
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            HuntConfigManager config,
            LivingEntity primaryTarget) {
        boolean prioritizeLooting = true;
        int swordScore = BotEquipmentHelper.getBestSwordScore(player, prioritizeLooting);
        int axeScore = BotEquipmentHelper.getBestAxeScore(player, false);

        boolean friendNear = hasProtectedEntityNearSweep(level, player, primaryTarget);
        boolean isFinisherHit = primaryTarget != null && primaryTarget.getHealth() <= 7.0f;
        boolean chooseSword = switch (config.getWeaponPreference()) {
            case SWORD -> swordScore > 0;
            case AXE -> (isFinisherHit && !friendNear && swordScore > 0) || (axeScore <= 0 && swordScore > 0);
            case AUTO_SMART -> {
                if (friendNear && axeScore > 0) {
                    yield false;
                }
                if (isFinisherHit && swordScore > 0) {
                    yield true;
                }
                yield swordScore > 0 && (swordScore >= axeScore);
            }
        };

        if (chooseSword) {
            if (!BotEquipmentHelper.ensureBestSwordInMainHand(player, gameMode, prioritizeLooting, 0)) {
                BotEquipmentHelper.ensureBestAxeInMainHand(player, gameMode, false, 0);
                return false;
            }
            return true;
        } else {
            if (!BotEquipmentHelper.ensureBestAxeInMainHand(player, gameMode, false, 0)) {
                return BotEquipmentHelper.ensureBestSwordInMainHand(player, gameMode, prioritizeLooting, 0);
            }
            return false;
        }
    }

    private boolean hasProtectedEntityNearSweep(ClientLevel level, LocalPlayer player, LivingEntity primaryTarget) {
        AABB box = player.getBoundingBox().inflate(4.0);
        for (LivingEntity le : level.getEntitiesOfClass(LivingEntity.class, box)) {
            if (le == player || le == primaryTarget || !le.isAlive() || le.isRemoved()) continue;
            if (isFriendlyProtected(le) || (le.isBaby() && HuntConfigManager.getInstance().isSkipBabies())) {
                if (le.distanceTo(primaryTarget) <= 2.6 || le.distanceTo(player) <= 3.2) {
                    return true;
                }
            }
        }
        return false;
    }

    private void checkHuntTargetDefeated(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            LivingEntity target) {
        if (!target.isAlive() || target.isRemoved() || target.isDeadOrDying() || target.getHealth() <= 0) {
            killCount++;
            lastKillCenter = target.blockPosition();
            recordHuntHotspot(lastKillCenter);
            unreachableTargets.remove(target.getUUID());
            selfDefenseAttackers.remove(target.getUUID());
            if (lockedTargetUUID != null && lockedTargetUUID.equals(target.getUUID())) {
                lockedTargetUUID = null;
                targetLockTicks = 0;
            }
            if (target.getUUID().equals(lastAttackedTargetUUID)) {
                lastAttackedTargetUUID = null;
                lastAttackedTargetPos = null;
            }
            rangedHelper.reset(client, player, gameMode);
            if (!isInventoryFull(player) && comboKillsWithoutCollect < 3
                    && hasNearbyComboTarget(player, level, HuntConfigManager.getInstance(), 7.5)) {
                comboKillsWithoutCollect++;
                return;
            }
            comboKillsWithoutCollect = 0;
            currentStage = HuntStage.COLLECT_DROPS;
            pendingDropWaitTicks = 30;
            dropStuckTicks = 0;
            lockedDrop = null;
        }
    }

    // =========================================================================
    // 2. تجميع الغنائم الساقطة (COLLECT_DROPS)
    // =========================================================================

    private void handleCollectDropsStage(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            HuntConfigManager config) {
        // إذا كان هناك عدو فوري يهاجم البوت أثناء التجميع، نعطي الأولوية للدفاع/الصيد القريب
        if (!selfDefenseAttackers.isEmpty()) {
            pendingDropWaitTicks = 0;
            currentStage = HuntStage.SEARCH_AND_HUNT;
            return;
        }

        if (lockedDrop != null && (!lockedDrop.isAlive() || lockedDrop.isRemoved() || ignoredDropIds.contains(lockedDrop.getId()))) {
            boolean wasCollected = !lockedDrop.isAlive() || lockedDrop.isRemoved();
            lockedDrop = null;
            dropStuckTicks = 0;
            if (wasCollected) {
                pendingDropWaitTicks = Math.max(pendingDropWaitTicks, 6);
            }
        }
        if (lockedDrop == null) {
            lockedDrop = findNearestDrop(player, level, config);
            dropStuckTicks = 0;
        }

        if (lockedDrop == null) {
            if (pendingDropWaitTicks > 0) {
                // الاقتراب لموقع القتل أثناء انتظار انتهاء أنيميشن الموت وسقوط اللوت (~20 تكة)
                if (lastKillCenter != null && activeMode != HuntConfigManager.HuntMode.SPOT) {
                    double killDistSq = player.distanceToSqr(lastKillCenter.getX() + 0.5, lastKillCenter.getY(), lastKillCenter.getZ() + 0.5);
                    if (killDistSq > 3.5 * 3.5 && killDistSq <= 28.0 * 28.0 && dropStuckTicks < 75) {
                        dropStuckTicks++;
                        pendingDropWaitTicks = Math.max(pendingDropWaitTicks, 15);
                        BotNavigator.NavResult walkRes = huntNavigator.navigateTo(
                            client, player, level, client.gameMode, Vec3.atBottomCenterOf(lastKillCenter),
                            true, 2.0, false, HUNT_ROTATION_SPEED, true, 3000,
                            FarmPathfinder.PathOptions.COMBAT_FOLLOW, false, true, null
                        );
                        if (walkRes != BotNavigator.NavResult.BLOCKED_UNREACHABLE) {
                            return;
                        }
                    }
                }
                pendingDropWaitTicks--;
                huntNavigator.clearPathOnly();
                BotEquipmentHelper.releaseMovementKeys(client);
                BotNavigator.maintainWaterBuoyancy(client, player, level, null);
                return;
            }
            currentStage = HuntStage.SEARCH_AND_HUNT;
            huntNavigator.clearPathOnly();
            return;
        }

        if (!canInventoryAcceptItem(player, lockedDrop.getItem())) {
            if (lootDepositRetryCooldownTicks <= 0 && isInventoryFull(player) && tryStartDepositCycle(client, player, level, config)) {
                lockedDrop = null;
                dropStuckTicks = 0;
                pendingDropWaitTicks = 0;
                return;
            }
            ignoredDropIds.add(lockedDrop.getId());
            lockedDrop = null;
            dropStuckTicks = 0;
            return;
        }

        double dx = lockedDrop.getX() - player.getX();
        double dz = lockedDrop.getZ() - player.getZ();
        double dy = Math.abs(lockedDrop.getY() - player.getY());
        double horizDistSq = dx * dx + dz * dz;
        double distSq = horizDistSq + dy * dy;

        // لا نتوقف بعيداً عن اللوت؛ نتوقف فقط عند ملامسته تماماً (< 0.40 بلوكة) لإتمام الالتقاط الآلي
        if (distSq <= 0.40 * 0.40) {
            dropStuckTicks++;
            BotEquipmentHelper.releaseMovementKeys(client);
            BotNavigator.maintainWaterBuoyancy(client, player, level, null);
            if (dropStuckTicks > 40) {
                ignoredDropIds.add(lockedDrop.getId());
                lockedDrop = null;
                dropStuckTicks = 0;
            }
            return;
        }

        dropStuckTicks++;
        if (dropStuckTicks > 95) {
            ignoredDropIds.add(lockedDrop.getId());
            lockedDrop = null;
            dropStuckTicks = 0;
            return;
        }

        if (activeMode == HuntConfigManager.HuntMode.SPOT && homePos != null
                && lockedDrop.distanceToSqr(homePos.getX() + 0.5, homePos.getY(), homePos.getZ() + 0.5) > 5.0 * 5.0) {
            ignoredDropIds.add(lockedDrop.getId());
            lockedDrop = null;
            return;
        }

        // خطوة مباشرة سريعة نحو الدروب إذا كان ملاصقاً ومكشوفاً بدون سياج أو حفرة لتسريع التقاطه
        if (horizDistSq <= 2.4 * 2.4 && dy <= 1.6
                && BotNavigator.isDirectGroundStepSafe(level, player.position(), lockedDrop.position(), 2.8)) {
            huntNavigator.clearPathOnly();
            BotEquipmentHelper.smoothLookAt(player, lockedDrop.getX(), lockedDrop.getY(), lockedDrop.getZ(), HUNT_ROTATION_SPEED);
            client.options.keyShift.setDown(false);
            client.options.keyUp.setDown(true);
            client.options.keyDown.setDown(false);
            client.options.keyLeft.setDown(false);
            client.options.keyRight.setDown(false);
            client.options.keySprint.setDown(false);
            player.setSprinting(false);
            BotNavigator.maintainWaterBuoyancy(client, player, level, null);
            return;
        }

        BotNavigator.NavResult navRes = huntNavigator.navigateTo(
            client, player, level, client.gameMode, lockedDrop.position(), false, 0.25,
            false, HUNT_ROTATION_SPEED, true, 2500,
            FarmPathfinder.PathOptions.COMBAT_FOLLOW, false, true, null
        );
        if (navRes == BotNavigator.NavResult.BLOCKED_UNREACHABLE) {
            ignoredDropIds.add(lockedDrop.getId());
            lockedDrop = null;
            dropStuckTicks = 0;
        }
    }

    private boolean canInventoryAcceptItem(LocalPlayer player, ItemStack dropStack) {
        return BotContainerHelper.canInventoryAcceptItem(player, dropStack);
    }

    private ItemEntity findNearestDrop(LocalPlayer player, ClientLevel level, HuntConfigManager config) {
        double radius = activeMode == HuntConfigManager.HuntMode.SPOT ? 5.0 : 20.0;
        BlockPos playerCenter = player.blockPosition();
        BlockPos killCenter = lastKillCenter != null ? lastKillCenter : playerCenter;
        double minX = Math.min(playerCenter.getX(), killCenter.getX()) - radius;
        double minY = Math.min(playerCenter.getY(), killCenter.getY()) - 6.0;
        double minZ = Math.min(playerCenter.getZ(), killCenter.getZ()) - radius;
        double maxX = Math.max(playerCenter.getX(), killCenter.getX()) + radius + 1.0;
        double maxY = Math.max(playerCenter.getY(), killCenter.getY()) + 6.0;
        double maxZ = Math.max(playerCenter.getZ(), killCenter.getZ()) + radius + 1.0;
        AABB box = new AABB(minX, minY, minZ, maxX, maxY, maxZ);

        List<HuntZone> activeZones = config.getActiveZones();
        ItemEntity best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (ItemEntity item : level.getEntitiesOfClass(ItemEntity.class, box)) {
            if (!item.isAlive() || item.isRemoved() || ignoredDropIds.contains(item.getId())) continue;
            if (!canInventoryAcceptItem(player, item.getItem())) continue;
            if (activeMode == HuntConfigManager.HuntMode.ZONE && !isNearAnyActiveZone(item.blockPosition(), activeZones, 3)) {
                continue;
            }
            double distSq = player.distanceToSqr(item);
            if (distSq < bestDistSq) {
                bestDistSq = distSq;
                best = item;
            }
        }
        return best;
    }

    private static boolean isNearAnyActiveZone(BlockPos pos, List<HuntZone> zones, int margin) {
        if (pos == null || zones == null) return false;
        for (HuntZone z : zones) {
            BlockPos min = z.getMinPos();
            BlockPos max = z.getMaxPos();
            if (pos.getX() >= min.getX() - margin && pos.getX() <= max.getX() + margin
                    && pos.getY() >= min.getY() - 2 && pos.getY() <= max.getY() + 2
                    && pos.getZ() >= min.getZ() - margin && pos.getZ() <= max.getZ() + margin) {
                return true;
            }
        }
        return false;
    }

    // =========================================================================
    // 3. الدورية والتمشيط عند خلو المحيط (PATROL_SWEEP)
    // =========================================================================

    private void handlePatrolSweepStage(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            HuntConfigManager config) {
        // فحص مستمر للأهداف أو الغنائم أثناء التمشيط
        LivingEntity spotted = findBestTarget(player, level, config);
        if (spotted != null) {
            currentPatrolWaypoint = null;
            currentStage = HuntStage.SEARCH_AND_HUNT;
            return;
        }
        ItemEntity drop = findNearestDrop(player, level, config);
        if (drop != null) {
            currentPatrolWaypoint = null;
            lockedDrop = drop;
            currentStage = HuntStage.COLLECT_DROPS;
            return;
        }

        if (currentPatrolWaypoint == null) {
            currentPatrolWaypoint = pickNextPatrolWaypoint(level, player, config);
            patrolWaypointTicks = 0;
        }
        if (currentPatrolWaypoint == null) {
            waitCooldownTicks = 20;
            currentStage = HuntStage.SEARCH_AND_HUNT;
            return;
        }

        patrolWaypointTicks++;
        if (patrolWaypointTicks > 240 || player.distanceToSqr(Vec3.atCenterOf(currentPatrolWaypoint)) <= 2.8 * 2.8) {
            advancePatrolIndex(config);
            currentPatrolWaypoint = null;
            patrolWaypointTicks = 0;
            waitCooldownTicks = 8;
            return;
        }

        BotNavigator.NavResult navRes = huntNavigator.navigateTo(
            client, player, level, gameMode, Vec3.atCenterOf(currentPatrolWaypoint),
            true, 2.0, false, HUNT_ROTATION_SPEED, true, 4000,
            FarmPathfinder.PathOptions.COMBAT_FOLLOW, false, true, null
        );
        if (navRes == BotNavigator.NavResult.BLOCKED_UNREACHABLE) {
            advancePatrolIndex(config);
            currentPatrolWaypoint = null;
            patrolWaypointTicks = 0;
        }
    }

    private void advancePatrolIndex(HuntConfigManager config) {
        if (activeMode == HuntConfigManager.HuntMode.ZONE && !config.getActiveZones().isEmpty()) {
            zonePatrolIndex = (zonePatrolIndex + 1) % config.getActiveZones().size();
        } else {
            patrolSectorIndex = (patrolSectorIndex + 1) % 24;
        }
    }

    private BlockPos pickNextPatrolWaypoint(ClientLevel level, LocalPlayer player, HuntConfigManager config) {
        if (activeMode == HuntConfigManager.HuntMode.ZONE) {
            List<HuntZone> activeZones = config.getActiveZones();
            if (activeZones.isEmpty()) return null;
            HuntZone z = activeZones.get(zonePatrolIndex % activeZones.size());
            BlockPos center = z.getCenterPos();
            BlockPos surface = findSafePatrolSurface(level, center.getX(), player.blockPosition().getY(), center.getZ());
            return surface != null ? surface : center;
        }

        BlockPos anchor = homePos != null ? homePos : player.blockPosition();
        int maxR = config.getPatrolRadius();
        int refY = player.blockPosition().getY();

        // إعطاء أولوية ذكية لذاكرة النقاط الغنية (Hotspots) بالتناوب مع قطاعات الدورية
        if (!huntHotspots.isEmpty() && (hotspotVisitCounter++ % 3 == 0)) {
            int hsIdx = (hotspotVisitCounter / 3) % huntHotspots.size();
            BlockPos hs = huntHotspots.get(hsIdx);
            if (player.distanceToSqr(Vec3.atCenterOf(hs)) > 8.0 * 8.0) {
                BlockPos hsSurface = findSafePatrolSurface(level, hs.getX(), hs.getY(), hs.getZ());
                if (hsSurface != null) {
                    return hsSurface;
                }
            }
        }

        double[] ringFractions = {0.35, 0.68, 0.94};

        for (int attempt = 0; attempt < 24; attempt++) {
            int idx = (patrolSectorIndex + attempt) % 24;
            int sector = idx % 8;
            int ringIdx = (idx / 8) % ringFractions.length;
            double angle = sector * (Math.PI / 4.0) + (ringIdx * Math.PI / 12.0);
            int radius = Math.max(8, (int) Math.round(maxR * ringFractions[ringIdx]));

            int wx = anchor.getX() + (int) Math.round(Math.cos(angle) * radius);
            int wz = anchor.getZ() + (int) Math.round(Math.sin(angle) * radius);
            BlockPos surface = findSafePatrolSurface(level, wx, refY, wz);
            if (surface != null) {
                patrolSectorIndex = idx;
                return surface;
            }
        }
        return null;
    }

    private BlockPos findSafePatrolSurface(ClientLevel level, int x, int refY, int z) {
        for (int dy = 14; dy >= -14; dy--) {
            BlockPos feet = new BlockPos(x, refY + dy, z);
            BlockState floor = level.getBlockState(feet.below());
            if (!FarmPathfinder.isHazard(floor)
                    && !FarmPathfinder.isHazard(level.getBlockState(feet))
                    && hasSolidWalkableFloor(level, feet.below(), floor)
                    && FarmPathfinder.isPassable(level, feet)
                    && FarmPathfinder.isPassable(level, feet.above())) {
                return feet;
            }
        }
        return null;
    }

    private boolean hasSolidWalkableFloor(ClientLevel level, BlockPos floorPos, BlockState floorState) {
        if (floorState.isAir()
                || floorState.is(BlockTags.FENCES)
                || floorState.is(BlockTags.WALLS)) {
            return false;
        }
        VoxelShape floorShape = floorState.getCollisionShape(level, floorPos);
        return !floorShape.isEmpty() && floorShape.max(Direction.Axis.Y) >= 0.45;
    }

    // =========================================================================
    // 4. تفريغ الغنائم في الصناديق (DEPOSIT_LOOT)
    // =========================================================================

    private boolean isInventoryFull(LocalPlayer player) {
        Inventory inv = player.getInventory();
        for (int i = 9; i < 36; i++) {
            if (inv.getItem(i).isEmpty()) {
                return false;
            }
        }
        return true;
    }

    private List<BlockPos> getEligibleLootChests(HuntConfigManager config) {
        List<BlockPos> ordered = new ArrayList<>();
        if (activeMode == HuntConfigManager.HuntMode.ZONE) {
            for (HuntZone zone : config.getActiveZones()) {
                ordered.addAll(zone.getLootChests());
            }
        }
        ordered.addAll(config.getGlobalLootChests());
        return ordered;
    }

    private BlockPos findNextLootChest(ClientLevel level, HuntConfigManager config) {
        for (BlockPos chest : getEligibleLootChests(config)) {
            if (!FarmAreaManager.containsStorageContainer(level, visitedDepositChests, chest)) {
                return chest;
            }
        }
        return null;
    }

    private boolean tryStartDepositCycle(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            HuntConfigManager config) {
        if (lootDepositRetryCooldownTicks > 0) {
            return false;
        }
        if (!hasAnyDepositableHuntLoot(player)) {
            lootDepositRetryCooldownTicks = 300;
            return false;
        }
        visitedDepositChests.clear();
        lootChestSession.reset();
        totalLootMovedInCycle = 0;
        lootDepositKeptAmmoSlot = -1;
        lootOpenCooldownTicks = 0;
        lootChestAimTicks = 0;
        BlockPos chest = findNextLootChest(level, config);
        if (chest == null) {
            if (!fullChestWarned) {
                fullChestWarned = true;
                sendChatMessage(client, "§e[Bot - Hunt] الحقيبة ممتلئة ولم يتم تحديد صندوق غنائم! حدده عبر: §b/bot hunt loot chest open");
            }
            return false;
        }
        fullChestWarned = false;
        targetDepositChestPos = chest;
        depositTimeoutTicks = 0;
        currentStage = HuntStage.DEPOSIT_LOOT;
        huntNavigator.reset(client);
        sendChatMessage(client, "§e[Bot - Hunt] الحقيبة ممتلئة! يتوجه البوت لتفريغ الغنائم في الصندوق...");
        return true;
    }

    private void handleDepositLootStage(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            HuntConfigManager config) {
        if (targetDepositChestPos == null) {
            lootChestSession.reset();
            currentStage = HuntStage.SEARCH_AND_HUNT;
            return;
        }

        if (BotContainerHelper.hasOpenContainer(player)) {
            BotEquipmentHelper.releaseMovementKeys(client);
            lootOpenCooldownTicks = 0;
            lootChestAimTicks = 0;

            if (!lootChestSession.isActive()) {
                lootDepositKeptAmmoSlot = findKeptAmmoSlotInMenu(player, player.containerMenu);
                lootDepositGoalBeforeCount = config.hasLootGoal()
                    ? countItemByCanonicalId(player, config.getGoalItemId())
                    : 0;
            }
            int keptAmmo = lootDepositKeptAmmoSlot;

            BotContainerHelper.StepResult result = lootChestSession.stepDeposit(
                client,
                player,
                gameMode,
                stack -> !BotEquipmentHelper.hasKeepableGearOrTool(player, stack)
                    && !BotFoodManager.getInstance().isAllowed(stack),
                (slotId, stack) -> !BotEquipmentHelper.hasKeepableGearOrTool(player, stack)
                    && !BotFoodManager.getInstance().isAllowed(stack)
                    && slotId != keptAmmo
            );
            if (!result.finished()) {
                return;
            }

            if (config.hasLootGoal()) {
                int goalAfter = countItemByCanonicalId(player, config.getGoalItemId());
                if (lootDepositGoalBeforeCount > goalAfter) {
                    goalDepositedCount += (lootDepositGoalBeforeCount - goalAfter);
                }
            }
            lootDepositGoalBeforeCount = 0;

            lootDepositKeptAmmoSlot = -1;
            totalLootMovedInCycle += result.actualMovedItems();
            sessionDepositedItems += result.actualMovedItems();
            markChestVisited(level, visitedDepositChests, targetDepositChestPos);

            if (result.actualMovedItems() > 0) {
                sendChatMessage(client, "§a[Bot - Hunt] تم تفريغ §e" + result.actualMovedItems() + " §aحبة غنائم في الصندوق بنجاح!");
            }

            if (goalCompletedPendingDeposit) {
                sendChatMessage(client, "§a[Bot - Hunt] اكتمل تفريغ غنائم الهدف بنجاح! إيقاف الصيد.");
                stop(client);
                return;
            }

            if (isInventoryFull(player)) {
                BlockPos nextChest = findNextLootChest(level, config);
                if (nextChest != null) {
                    sendChatMessage(client, "§6[Bot - Hunt] الصندوق ممتلئ وما زالت الحقيبة ممتلئة؛ يتوجه للصندوق التالي...");
                    targetDepositChestPos = nextChest;
                    depositTimeoutTicks = 0;
                    lootOpenCooldownTicks = 12;
                    huntNavigator.reset(client);
                    return;
                }
                if (totalLootMovedInCycle == 0 && !hasAnyDepositableHuntLoot(player)) {
                    lootDepositRetryCooldownTicks = 300;
                    targetDepositChestPos = null;
                    visitedDepositChests.clear();
                    currentStage = HuntStage.SEARCH_AND_HUNT;
                    sendChatMessage(client, "§e[Bot - Hunt] الحقيبة ممتلئة بمعدات محمية لا يمكن إيداعها؛ تأجيل التفريغ 15 ثانية.");
                    return;
                }
                sendChatMessage(client, "§c[Bot - Hunt] جميع صناديق الغنائم ممتلئة! إيقاف الصيد لحين تفريغ الصناديق.");
                stop(client);
                return;
            }

            targetDepositChestPos = null;
            visitedDepositChests.clear();
            ignoredDropIds.clear();
            currentStage = HuntStage.SEARCH_AND_HUNT;
            waitCooldownTicks = 15;
            return;
        } else {
            lootChestSession.reset();
            lootDepositKeptAmmoSlot = -1;
        }

        if (lootOpenCooldownTicks > 0) {
            BotEquipmentHelper.releaseMovementKeys(client);
            BotNavigator.maintainWaterBuoyancy(client, player, level, null);
            return;
        }

        depositTimeoutTicks++;
        double cx = targetDepositChestPos.getX() + 0.5;
        double cy = targetDepositChestPos.getY() + 0.5;
        double cz = targetDepositChestPos.getZ() + 0.5;
        double distSq = player.distanceToSqr(cx, cy, cz);
        boolean chestMissing = distSq <= 8.0 * 8.0 && !FarmAreaManager.isStorageContainerBlock(level.getBlockState(targetDepositChestPos));

        if (chestMissing || depositTimeoutTicks > 400) {
            markChestVisited(level, visitedDepositChests, targetDepositChestPos);
            BlockPos nextChest = findNextLootChest(level, config);
            if (nextChest != null) {
                sendChatMessage(client, "§e[Bot - Hunt] تعذر فتح الصندوق الحالي؛ الانتقال لصندوق الغنائم التالي...");
                targetDepositChestPos = nextChest;
                depositTimeoutTicks = 0;
                lootOpenCooldownTicks = 10;
                huntNavigator.reset(client);
                return;
            }
            sendChatMessage(client, "§c[Bot - Hunt] تعذر الوصول لأي صندوق غنائم! إيقاف الصيد.");
            stop(client);
            return;
        }

        if (distSq > 2.8 * 2.8) {
            lootChestAimTicks = 0;
            huntNavigator.navigateTo(
                client, player, level, gameMode, new Vec3(cx, cy, cz),
                false, 2.4, false, HUNT_ROTATION_SPEED, true, 2500,
                FarmPathfinder.PathOptions.COMBAT_FOLLOW, false, true, null
            );
        } else {
            huntNavigator.clearPathOnly();
            BotEquipmentHelper.releaseMovementKeys(client);
            BotContainerHelper.prepareForChestInteract(client, player);
            BotEquipmentHelper.smoothLookAt(player, cx, cy, cz, HUNT_ROTATION_SPEED);
            lootChestAimTicks++;
            if (lootChestAimTicks < 3) {
                return;
            }
            lootChestAimTicks = 0;
            BlockHitResult hit = new BlockHitResult(new Vec3(cx, cy, cz), Direction.UP, targetDepositChestPos, false);
            BotGlobalManager.getInstance().notifyBotContainerInteraction();
            gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
            player.swing(InteractionHand.MAIN_HAND);
            lootOpenCooldownTicks = 20;
        }
    }

    private int findKeptAmmoSlotInMenu(LocalPlayer player, AbstractContainerMenu menu) {
        if (player == null || menu == null) return -1;
        if (!BotEquipmentHelper.hasMatchingItem(player, BotEquipmentHelper::isRangedWeapon, true)) {
            return -1;
        }
        int keptAmmoSlot = -1;
        int maxAmmoCount = -1;
        for (int slotId = 0; slotId < menu.slots.size(); slotId++) {
            var slot = menu.getSlot(slotId);
            if (slot.container != player.getInventory()) continue;
            ItemStack stack = slot.getItem();
            if (!stack.isEmpty() && BotEquipmentHelper.isAmmoItem(stack) && stack.getCount() > maxAmmoCount) {
                maxAmmoCount = stack.getCount();
                keptAmmoSlot = slotId;
            }
        }
        return keptAmmoSlot;
    }

    private boolean hasAnyDepositableHuntLoot(LocalPlayer player) {
        if (player == null) return false;
        boolean hasRanged = BotEquipmentHelper.hasMatchingItem(player, BotEquipmentHelper::isRangedWeapon, true);
        int keptAmmoInvIndex = -1;
        if (hasRanged) {
            int maxAmmo = -1;
            Inventory inv = player.getInventory();
            for (int i = 0; i < 36; i++) {
                ItemStack s = inv.getItem(i);
                if (!s.isEmpty() && BotEquipmentHelper.isAmmoItem(s) && s.getCount() > maxAmmo) {
                    maxAmmo = s.getCount();
                    keptAmmoInvIndex = i;
                }
            }
        }
        Inventory inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack stack = inv.getItem(i);
            if (stack.isEmpty()) continue;
            if (BotEquipmentHelper.hasKeepableGearOrTool(player, stack)) continue;
            if (BotFoodManager.getInstance().isAllowed(stack)) continue;
            if (i == keptAmmoInvIndex) continue;
            return true;
        }
        return false;
    }

    private static void markChestVisited(ClientLevel level, Set<BlockPos> visited, BlockPos pos) {
        if (pos == null || visited == null) return;
        visited.add(pos.immutable());
        BlockPos half = FarmAreaManager.getConnectedChestHalf(level, pos);
        if (half != null) visited.add(half);
    }

    // =========================================================================
    // 5. الطعام والنوم الليلي
    // =========================================================================

    private boolean handleHuntingEating(Minecraft client, LocalPlayer player, MultiPlayerGameMode gameMode) {
        int food = player.getFoodData().getFoodLevel();
        float health = player.getHealth();
        boolean needFood = food <= 14 || (isEating && player.getFoodData().needsFood()) || (health < 14.0f && player.getFoodData().needsFood());

        if (!needFood) {
            stopHuntingEating(client, player, gameMode);
            return false;
        }

        BotFoodManager foodMgr = BotFoodManager.getInstance();
        if (!foodMgr.hasEdibleAllowedFood(player)) {
            stopHuntingEating(client, player, gameMode);
            if (hungryAlertCooldown <= 0) {
                sendChatMessage(client, "§e[Bot - Hunt] أنا جائع ولا يوجد طعام مسموح في الحقيبة! (/bot food add)");
                hungryAlertCooldown = 1200;
            }
            return false;
        }

        int foodSlot = foodMgr.ensureBestFoodInHotbar(player, gameMode, FOOD_HOTBAR_SLOT, -1);
        if (foodSlot == -1) {
            stopHuntingEating(client, player, gameMode);
            return false;
        }

        BotEquipmentHelper.selectHotbarSlot(player, foodSlot);
        if (isEating && lastFoodLevel != -1 && food > lastFoodLevel) {
            eatingTicks = 0;
        }
        lastFoodLevel = food;
        isEating = true;
        eatingTicks++;

        if (player.isUsingItem() && player.getUseItem().is(Items.SHIELD)) {
            gameMode.releaseUsingItem(player);
            player.stopUsingItem();
        }
        client.options.keyUse.setDown(true);
        if (!player.isUsingItem()) {
            gameMode.useItem(player, InteractionHand.MAIN_HAND);
            player.startUsingItem(InteractionHand.MAIN_HAND);
        }

        if (eatingTicks > 45) {
            stopHuntingEating(client, player, gameMode);
        }
        return true;
    }

    private void stopHuntingEating(Minecraft client, LocalPlayer player, MultiPlayerGameMode gameMode) {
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

    private void handleSleepStage(Minecraft client, LocalPlayer player, ClientLevel level, MultiPlayerGameMode gameMode) {
        if (!FarmAreaManager.isBedDimensionSupported(level)) {
            currentStage = HuntStage.SEARCH_AND_HUNT;
            return;
        }
        if (player.isSleeping()) {
            BotEquipmentHelper.releaseMovementKeys(client);
            if (client.options != null) client.options.keyUse.setDown(false);
            return;
        }

        boolean stillNight = level.isThundering() || level.getSkyDarken() >= 4;
        if (!stillNight) {
            targetBedPos = null;
            bedAlertSent = false;
            currentStage = HuntStage.SEARCH_AND_HUNT;
            return;
        }

        BlockPos bedPos = FarmAreaManager.getInstance().getBedPos();
        if (bedPos != null && !isUnoccupiedBed(level, bedPos)) {
            bedPos = null;
        }
        if (bedPos == null) {
            if (targetBedPos == null || !isUnoccupiedBed(level, targetBedPos)) {
                targetBedPos = findNearbyUnoccupiedBed(player, level, 36);
            }
            bedPos = targetBedPos;
        }

        if (bedPos == null) {
            if (!bedAlertSent) {
                sendChatMessage(client, "§e[Bot - Hunt] حل الليل ولا يوجد سرير متاح قريب؛ استئناف الصيد الحذر.");
                bedAlertSent = true;
            }
            currentStage = HuntStage.SEARCH_AND_HUNT;
            return;
        }

        double bx = bedPos.getX() + 0.5;
        double by = bedPos.getY() + 0.5;
        double bz = bedPos.getZ() + 0.5;
        double distSq = player.distanceToSqr(bx, by, bz);

        if (distSq > 2.6 * 2.6) {
            BotNavigator.NavResult navRes = huntNavigator.navigateTo(
                client, player, level, gameMode, new Vec3(bx, by, bz),
                false, 2.2, false, HUNT_ROTATION_SPEED, true, 2500,
                FarmPathfinder.PathOptions.COMBAT_FOLLOW, false, true, null
            );
            if (navRes == BotNavigator.NavResult.BLOCKED_UNREACHABLE) {
                targetBedPos = null;
                currentStage = HuntStage.SEARCH_AND_HUNT;
            }
        } else {
            huntNavigator.clearPathOnly();
            BotEquipmentHelper.releaseMovementKeys(client);
            int safeSlot = BotEquipmentHelper.findSafeInteractionSlot(player);
            if (safeSlot != -1) {
                BotEquipmentHelper.selectHotbarSlot(player, safeSlot);
            }
            BotEquipmentHelper.smoothLookAt(player, bx, by, bz, HUNT_ROTATION_SPEED);
            BlockHitResult hit = new BlockHitResult(new Vec3(bx, by, bz), Direction.UP, bedPos, false);
            gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
            player.swing(InteractionHand.MAIN_HAND);
            waitCooldownTicks = 20;
        }
    }

    private BlockPos findNearbyUnoccupiedBed(LocalPlayer player, ClientLevel level, int radius) {
        BlockPos origin = player.blockPosition();
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (int dy = -4; dy <= 5; dy++) {
            for (int dx = -radius; dx <= radius; dx += 1) {
                for (int dz = -radius; dz <= radius; dz += 1) {
                    BlockPos pos = origin.offset(dx, dy, dz);
                    if (isUnoccupiedBed(level, pos)) {
                        double d = player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
                        if (d < bestDist) {
                            bestDist = d;
                            best = pos.immutable();
                        }
                    }
                }
            }
        }
        return best;
    }

    private boolean isUnoccupiedBed(ClientLevel level, BlockPos pos) {
        if (level == null || pos == null) return false;
        BlockState state = level.getBlockState(pos);
        if (!(state.getBlock() instanceof BedBlock) && !state.is(BlockTags.BEDS)) {
            return false;
        }
        if (state.hasProperty(BedBlock.OCCUPIED) && state.getValue(BedBlock.OCCUPIED)) {
            return false;
        }
        if (state.hasProperty(BedBlock.FACING) && state.hasProperty(BedBlock.PART)) {
            Direction facing = state.getValue(BedBlock.FACING);
            BedPart part = state.getValue(BedBlock.PART);
            BlockPos partnerPos = part == BedPart.HEAD ? pos.relative(facing.getOpposite()) : pos.relative(facing);
            BlockState partnerState = level.getBlockState(partnerPos);
            if (partnerState.hasProperty(BedBlock.OCCUPIED) && partnerState.getValue(BedBlock.OCCUPIED)) {
                return false;
            }
        }
        return true;
    }

    private LivingEntity findEntityByUuid(ClientLevel level, LocalPlayer player, UUID uuid, double radius) {
        AABB box = player.getBoundingBox().inflate(radius);
        for (LivingEntity e : level.getEntitiesOfClass(LivingEntity.class, box)) {
            if (e.getUUID().equals(uuid)) {
                return e;
            }
        }
        return null;
    }

    // =========================================================================
    // 6. التكاثر والجز التلقائي للحظائر، الانسحاب التكتيكي، وذاكرة الصيد
    // =========================================================================

    private void recordHuntHotspot(BlockPos killPos) {
        if (killPos == null || activeMode != HuntConfigManager.HuntMode.PATROL) return;
        for (BlockPos existing : huntHotspots) {
            if (existing.distSqr(killPos) <= 10.0 * 10.0) {
                return;
            }
        }
        huntHotspots.add(killPos.immutable());
        if (huntHotspots.size() > 10) {
            huntHotspots.remove(0);
        }
    }

    private boolean hasNearbyComboTarget(LocalPlayer player, ClientLevel level, HuntConfigManager config, double radius) {
        if (player == null || level == null || config == null) return false;
        List<HuntZone> activeZones = config.getActiveZones();
        Map<String, Map<EntityType<?>, Integer>> zoneCounts = activeMode == HuntConfigManager.HuntMode.ZONE
            ? countAdultsPerZone(level, activeZones)
            : Map.of();
        AABB box = player.getBoundingBox().inflate(radius, 4.0, radius);
        for (LivingEntity cand : level.getEntitiesOfClass(LivingEntity.class, box)) {
            if (isValidHuntCandidate(player, cand, config, activeZones, zoneCounts, Math.max(radius, config.getPatrolRadius()))
                    && player.distanceTo(cand) <= radius) {
                return true;
            }
        }
        return false;
    }

    private static boolean isRangedHostileMob(LivingEntity entity) {
        String id = MobTypeRegistry.getCanonicalMobId(entity);
        if (id == null) return false;
        return switch (id) {
            case "minecraft:skeleton",
                 "minecraft:stray",
                 "minecraft:bogged",
                 "minecraft:pillager",
                 "minecraft:blaze",
                 "minecraft:witch" -> true;
            default -> false;
        };
    }

    private static int countItemByCanonicalId(LocalPlayer player, String canonicalItemId) {
        if (player == null || canonicalItemId == null || canonicalItemId.isBlank()) return 0;
        Identifier id = Identifier.tryParse(canonicalItemId);
        if (id == null || !BuiltInRegistries.ITEM.containsKey(id)) return 0;
        Item targetItem = BuiltInRegistries.ITEM.getValue(id);
        int total = 0;
        Inventory inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && s.is(targetItem)) {
                total += s.getCount();
            }
        }
        if (!player.getOffhandItem().isEmpty() && player.getOffhandItem().is(targetItem)) {
            total += player.getOffhandItem().getCount();
        }
        return total;
    }

    private boolean shouldTriggerTacticalRetreat(LocalPlayer player) {
        if (player == null) return false;
        boolean hasFood = BotFoodManager.getInstance().hasEdibleAllowedFood(player);
        if (player.getHealth() <= 6.0f && !hasFood) {
            retreatReason = "صحة حرجة دون طعام متاح";
            return true;
        }
        if (player.getHealth() <= 5.0f && !selfDefenseAttackers.isEmpty()) {
            retreatReason = "صحة حرجة تحت الهجوم";
            return true;
        }
        int swordScore = BotEquipmentHelper.getBestSwordScore(player, true);
        int axeScore = BotEquipmentHelper.getBestAxeScore(player, false);
        if (swordScore <= 0 && axeScore <= 0 && !BotEquipmentHelper.hasUsableRangedWeapon(player)) {
            retreatReason = "لا يوجد أي سلاح صالح للاستمرار";
            return true;
        }
        return false;
    }

    private void startTacticalRetreat(Minecraft client, LocalPlayer player, MultiPlayerGameMode gameMode) {
        rangedHelper.reset(client, player, gameMode);
        BotCombatManager.releaseShield(client, player, gameMode);
        huntNavigator.reset(client);
        currentStage = HuntStage.RETREAT;
        retreatTicks = 0;
        sendChatMessage(client, "§c[Bot - Hunt] تفعيل الانسحاب التكتيكي الآمن (" + (retreatReason != null ? retreatReason : "خطر") + ")! العودة إلى نقطة الأمان...");
    }

    private void handleRetreatStage(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            HuntConfigManager config) {
        retreatTicks++;
        if (BotFoodManager.getInstance().hasEdibleAllowedFood(player) && player.getFoodData().needsFood()) {
            handleHuntingEating(client, player, gameMode);
        }

        // إذا تعافى البوت وعاد لديه سلاح وأمان كافٍ يعود للصيد
        boolean hasWeapon = BotEquipmentHelper.getBestSwordScore(player, true) > 0
            || BotEquipmentHelper.getBestAxeScore(player, false) > 0
            || BotEquipmentHelper.hasUsableRangedWeapon(player);
        if (hasWeapon && player.getHealth() >= 14.0f && selfDefenseAttackers.isEmpty()) {
            sendChatMessage(client, "§a[Bot - Hunt] تم استعادة الأمان والصحة؛ استئناف الصيد!");
            retreatReason = null;
            retreatTicks = 0;
            currentStage = HuntStage.SEARCH_AND_HUNT;
            return;
        }

        if (homePos != null && player.distanceToSqr(Vec3.atCenterOf(homePos)) > 3.0 * 3.0 && retreatTicks < 360) {
            huntNavigator.navigateTo(
                client, player, level, gameMode, Vec3.atCenterOf(homePos),
                true, 2.0, isEating, HUNT_ROTATION_SPEED, true, 5000,
                FarmPathfinder.PathOptions.COMBAT_FOLLOW, false, true, null
            );
            return;
        }

        // وصل إلى نقطة الأمان ولم يتعافَ أو نفدت موارده: توقف آمن
        if (!hasWeapon || (!BotFoodManager.getInstance().hasEdibleAllowedFood(player) && player.getHealth() < 12.0f) || retreatTicks >= 360) {
            sendChatMessage(client, "§c[Bot - Hunt] وصل البوت لنقطة الأمان وأوقف الصيد حفاظاً على حياته (" + (retreatReason != null ? retreatReason : "حماية ذاتية") + ").");
            stop(client);
            return;
        }

        BotEquipmentHelper.releaseMovementKeys(client);
        BotNavigator.maintainWaterBuoyancy(client, player, level, null);
    }

    private boolean hasPendingBreedOrShearTask(LocalPlayer player, ClientLevel level, HuntConfigManager config) {
        if (config.isAutoShear() && findItemSlotInInventory(player, Items.SHEARS) != -1
                && findShearableSheepInZones(player, level, config.getActiveZones()) != null) {
            return true;
        }
        if (config.isAutoBreed() && findBreedableAnimalInZones(player, level, config.getActiveZones()) != null) {
            return true;
        }
        return false;
    }

    private void handleBreedAndShearStage(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            HuntConfigManager config) {
        if (!selfDefenseAttackers.isEmpty() || activeMode != HuntConfigManager.HuntMode.ZONE) {
            currentStage = HuntStage.SEARCH_AND_HUNT;
            return;
        }
        breedStageTicks++;
        if (breedStageTicks > 260) {
            currentStage = HuntStage.SEARCH_AND_HUNT;
            return;
        }

        List<HuntZone> activeZones = config.getActiveZones();

        // 1. أولوية للجزّ التلقائي لـ Sheep عند توفر Shears
        if (config.isAutoShear()) {
            if (findItemSlotInInventory(player, Items.SHEARS) != -1) {
                LivingEntity sheep = findShearableSheepInZones(player, level, activeZones);
                if (sheep != null) {
                    interactAnimalInZone(client, player, level, gameMode, sheep, Items.SHEARS, true);
                    return;
                }
            }
        }

        // 2. التكاثر التلقائي للأزواج البالغة داخل الحظائر عند توفر العلف المناسب
        if (config.isAutoBreed()) {
            Animal animal = findBreedableAnimalInZones(player, level, activeZones);
            if (animal != null) {
                Item foodItem = findBreedFoodItemForAnimal(player, animal);
                if (foodItem != null) {
                    interactAnimalInZone(client, player, level, gameMode, animal, foodItem, false);
                    return;
                }
            }
        }

        // انتهت مهام التكاثر والجز: اجمع أي صوف ساقط أو عد للبحث
        ItemEntity woolDrop = findNearestDrop(player, level, config);
        if (woolDrop != null) {
            lockedDrop = woolDrop;
            currentStage = HuntStage.COLLECT_DROPS;
            pendingDropWaitTicks = 10;
            return;
        }
        currentStage = HuntStage.SEARCH_AND_HUNT;
    }

    private void interactAnimalInZone(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            LivingEntity target,
            Item requiredItem,
            boolean isShear) {
        double dist = player.distanceTo(target);
        if (dist > 3.1) {
            huntNavigator.navigateTo(
                client, player, level, gameMode, target.position(),
                false, 2.2, false, HUNT_ROTATION_SPEED, true, 3000,
                FarmPathfinder.PathOptions.COMBAT_FOLLOW, false, true, null
            );
            return;
        }

        huntNavigator.clearPathOnly();
        BotEquipmentHelper.releaseMovementKeys(client);
        BotEquipmentHelper.smoothLookAt(player, target.getX(), target.getEyeY() - 0.2, target.getZ(), 45.0f);
        if (breedInteractCooldown > 0) {
            return;
        }

        if (!BotEquipmentHelper.ensureBestInMainHand(player, gameMode, stack -> !stack.isEmpty() && stack.is(requiredItem) ? 1 : 0, 1, 7)) {
            currentStage = HuntStage.SEARCH_AND_HUNT;
            return;
        }
        gameMode.interact(player, target, new EntityHitResult(target), InteractionHand.MAIN_HAND);
        player.swing(InteractionHand.MAIN_HAND);
        breedInteractCooldown = 10;
        breedStageTicks = 0;

        if (isShear) {
            recentlyShearedSheep.put(target.getUUID(), 1200);
            shearCount++;
        } else {
            recentlyBredAnimals.put(target.getUUID(), 6000);
            breedCount++;
        }
    }

    private LivingEntity findShearableSheepInZones(LocalPlayer player, ClientLevel level, List<HuntZone> activeZones) {
        if (activeZones == null || activeZones.isEmpty()) return null;
        LivingEntity best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (HuntZone zone : activeZones) {
            AABB box = new AABB(
                zone.getMinPos().getX(), zone.getMinPos().getY(), zone.getMinPos().getZ(),
                zone.getMaxPos().getX() + 1.0, zone.getMaxPos().getY() + 1.0, zone.getMaxPos().getZ() + 1.0
            );
            for (LivingEntity e : level.getEntitiesOfClass(LivingEntity.class, box)) {
                if (!"minecraft:sheep".equals(MobTypeRegistry.getCanonicalMobId(e)) || !e.isAlive() || e.isRemoved() || e.isBaby()) continue;
                if (recentlyShearedSheep.containsKey(e.getUUID())) continue;
                if (!zone.contains(e.blockPosition())) continue;
                double d = player.distanceToSqr(e);
                if (d < bestDistSq) {
                    bestDistSq = d;
                    best = e;
                }
            }
        }
        return best;
    }

    private Animal findBreedableAnimalInZones(LocalPlayer player, ClientLevel level, List<HuntZone> activeZones) {
        if (activeZones == null || activeZones.isEmpty()) return null;
        Animal best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (HuntZone zone : activeZones) {
            AABB box = new AABB(
                zone.getMinPos().getX(), zone.getMinPos().getY(), zone.getMinPos().getZ(),
                zone.getMaxPos().getX() + 1.0, zone.getMaxPos().getY() + 1.0, zone.getMaxPos().getZ() + 1.0
            );
            for (Animal animal : level.getEntitiesOfClass(Animal.class, box)) {
                if (!animal.isAlive() || animal.isRemoved() || animal.isBaby() || animal.isInLove()) continue;
                if (recentlyBredAnimals.containsKey(animal.getUUID())) continue;
                if (!zone.contains(animal.blockPosition())) continue;
                if (findBreedFoodItemForAnimal(player, animal) == null) continue;
                double d = player.distanceToSqr(animal);
                if (d < bestDistSq) {
                    bestDistSq = d;
                    best = animal;
                }
            }
        }
        return best;
    }

    private static Item findBreedFoodItemForAnimal(LocalPlayer player, Animal animal) {
        if (player == null || animal == null) return null;
        String id = MobTypeRegistry.getCanonicalMobId(animal);
        if (id == null) return null;
        if ("minecraft:cow".equals(id) || "minecraft:mooshroom".equals(id) || "minecraft:sheep".equals(id)) {
            return findItemSlotInInventory(player, Items.WHEAT) != -1 ? Items.WHEAT : null;
        }
        if ("minecraft:pig".equals(id)) {
            if (findItemSlotInInventory(player, Items.CARROT) != -1) return Items.CARROT;
            if (findItemSlotInInventory(player, Items.POTATO) != -1) return Items.POTATO;
            return findItemSlotInInventory(player, Items.BEETROOT) != -1 ? Items.BEETROOT : null;
        }
        if ("minecraft:chicken".equals(id)) {
            if (findItemSlotInInventory(player, Items.WHEAT_SEEDS) != -1) return Items.WHEAT_SEEDS;
            if (findItemSlotInInventory(player, Items.BEETROOT_SEEDS) != -1) return Items.BEETROOT_SEEDS;
            if (findItemSlotInInventory(player, Items.MELON_SEEDS) != -1) return Items.MELON_SEEDS;
            return findItemSlotInInventory(player, Items.PUMPKIN_SEEDS) != -1 ? Items.PUMPKIN_SEEDS : null;
        }
        return null;
    }

    private static int findItemSlotInInventory(LocalPlayer player, Item item) {
        if (player == null || item == null) return -1;
        Inventory inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && s.is(item)) {
                return i;
            }
        }
        return -1;
    }

    private void sendChatMessage(Minecraft client, String msg) {
        if (client != null && client.player != null) {
            client.player.sendSystemMessage(Component.literal(msg));
        }
    }
}
