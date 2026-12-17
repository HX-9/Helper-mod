package com.helpermod.bot;

import com.helpermod.bot.hunt.HuntConfigManager;
import com.helpermod.bot.hunt.MobHuntController;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.Collection;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Predicate;

/**
 * وحدة مستقلة لإدارة دورة حياة معدات وحبوب الزراعة عند تغيير الأنشطة:
 * 1. عند مغادرة الزراعة إلى نشاط آخر (الاتباع أو الصيد) أو عند طلب إيقاف الزراعة المنظم:
 *    - تودع جميع الحبوب والمحاصيل (دون الاحتفاظ بـ 64 بذرة) في صناديق الحبوب والمحاصيل.
 *    - تنقل الفأس الزراعي من اليد اليسرى وتودع جميع الفؤوس الزراعية والسماد في صندوق السماد.
 *    - تنفّذ الانتقال التلقائي إلى النشاط المطلوب بعد إنهاء التخزين.
 * 2. عند العودة إلى الزراعة:
 *    - تجلب أفضل فأس زراعي من صندوق السماد إذا لم يكن لدى البوت فأس زراعي.
 */
public final class FarmGearManager {

    public enum PendingActivityType {
        NONE,
        FOLLOW,
        HUNT
    }

    public record PendingActivity(
            PendingActivityType type,
            String followPlayerName,
            HuntConfigManager.HuntMode huntMode) {

        public static final PendingActivity STOP_ONLY = new PendingActivity(PendingActivityType.NONE, null, null);

        public static PendingActivity follow(String playerName) {
            return new PendingActivity(PendingActivityType.FOLLOW, playerName, null);
        }

        public static PendingActivity hunt(HuntConfigManager.HuntMode mode) {
            return new PendingActivity(PendingActivityType.HUNT, null, mode);
        }

        public String getArabicSummary() {
            return switch (type) {
                case FOLLOW -> "وضع الاتباع (§e" + followPlayerName + "§b)";
                case HUNT -> "وضع الصيد (§e" + (huntMode != null ? huntMode.getArabicName() : "تلقائي") + "§b)";
                case NONE -> "إيقاف الزراعة";
            };
        }
    }

    @FunctionalInterface
    public interface ChestApproachDelegate {
        /**
         * التحرك نحو الحاوية وفتحها بأمان؛ يرجع false إذا لم تعد البلوكة حاوية صالحة.
         */
        boolean navigateAndOpen(Minecraft client, LocalPlayer player, ClientLevel level, MultiPlayerGameMode gameMode, BlockPos chestPos);
    }

    private enum StoreSubStage {
        NONE,
        SEEDS_AND_CROPS,
        FERTILIZER_TOOLS
    }

    private record StoreStop(
            FarmArea area,
            BlockPos chestPos,
            FarmArea.ChestRole role,
            Set<FarmCrop> targetOutputCrops,
            Set<FarmCrop> targetSeedCrops,
            Set<FarmCrop> excludedOutputCrops,
            Set<FarmCrop> excludedSeedCrops,
            boolean acceptAnyUnassignedCrop,
            boolean acceptAnyUnassignedSeed) {

        boolean matchesItem(Item item) {
            if (!FarmBotController.isFarmDepositItemStatic(item)) {
                return false;
            }
            FarmCrop distinctSeedCrop = FarmBotController.getCropForDistinctSeedItemStatic(item);
            if (distinctSeedCrop != null) {
                if (targetSeedCrops.contains(distinctSeedCrop)) return true;
                return acceptAnyUnassignedSeed && !excludedSeedCrops.contains(distinctSeedCrop);
            }
            FarmCrop outputCrop = FarmBotController.getCropForOutputItemStatic(item);
            if (outputCrop != null) {
                if (targetOutputCrops.contains(outputCrop)) return true;
                return acceptAnyUnassignedCrop && !excludedOutputCrops.contains(outputCrop);
            }
            if (FarmBotController.isOtherSeedMiscItemStatic(item)) {
                return acceptAnyUnassignedSeed || acceptAnyUnassignedCrop;
            }
            return acceptAnyUnassignedCrop;
        }
    }

    private PendingActivity pendingActivity = PendingActivity.STOP_ONLY;
    private StoreSubStage storeSubStage = StoreSubStage.NONE;
    private StoreStop activeStoreStop = null;
    private final Set<BlockPos> visitedStoreChests = new HashSet<>();
    private int storeTimeoutTicks = 0;
    private int offhandPrepTicks = 0;

    private BlockPos fetchTargetChestPos = null;
    private int fetchTimeoutTicks = 0;

    private final BotContainerHelper.ChestTransferSession transferSession = new BotContainerHelper.ChestTransferSession();

    public void reset() {
        pendingActivity = PendingActivity.STOP_ONLY;
        storeSubStage = StoreSubStage.NONE;
        activeStoreStop = null;
        visitedStoreChests.clear();
        storeTimeoutTicks = 0;
        offhandPrepTicks = 0;
        fetchTargetChestPos = null;
        fetchTimeoutTicks = 0;
        transferSession.reset();
    }

    public void pauseForUserControl() {
        transferSession.reset();
        offhandPrepTicks = 0;
    }

    public PendingActivity getPendingActivity() {
        return pendingActivity;
    }

    public void updatePendingActivity(PendingActivity nextActivity) {
        this.pendingActivity = nextActivity != null ? nextActivity : PendingActivity.STOP_ONLY;
    }

    public boolean isStoreActive() {
        return storeSubStage != StoreSubStage.NONE;
    }

    public boolean hasAnyFarmSeedsOrCrops(LocalPlayer player) {
        if (player == null) return false;
        Inventory inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack stack = inv.getItem(i);
            if (!stack.isEmpty() && FarmBotController.isFarmDepositItemStatic(stack.getItem())) {
                return true;
            }
        }
        return false;
    }

    public boolean hasAnyFarmGearTools(LocalPlayer player) {
        if (player == null) return false;
        return BotContainerHelper.hasHoe(player)
            || BotContainerHelper.countMatchingInPlayerInventory(player, s -> s.is(Items.BONE_MEAL), true) > 0;
    }

    public boolean shouldFetchFarmGearOnStart(LocalPlayer player) {
        if (player == null) return false;
        BlockPos fertChest = FarmAreaManager.getInstance().getFertilizerChestPos();
        if (fertChest == null) return false;
        return !BotContainerHelper.hasHoe(player);
    }

    public boolean beginFetchFarmGear(Minecraft client) {
        if (client == null || client.player == null) return false;
        BlockPos fertChest = FarmAreaManager.getInstance().getFertilizerChestPos();
        if (fertChest == null || BotContainerHelper.hasHoe(client.player)) {
            return false;
        }
        reset();
        this.fetchTargetChestPos = fertChest.immutable();
        this.fetchTimeoutTicks = 0;
        sendChat(client, "§e[Bot] لا يوجد فأس زراعي في الحقيبة؛ يتوجه البوت أولاً إلى صندوق السماد لجلب معدات الزراعة...");
        return true;
    }

    /**
     * بدء تسلسل إيداع كل حبوب/محاصيل الزراعة ومعداتها قبل مغادرة الزراعة إلى نشاط آخر أو التوقف.
     *
     * @return true إذا بدأ تسلسل الإيداع، أو false إذا لم يكن هناك شيء لإيداعه أو لا توجد صناديق فينتقل فوراً.
     */
    public boolean beginStoreFarmGear(Minecraft client, PendingActivity nextActivity) {
        if (client == null || client.player == null || client.level == null) {
            return false;
        }

        LocalPlayer player = client.player;
        ClientLevel level = client.level;
        reset();
        this.pendingActivity = nextActivity != null ? nextActivity : PendingActivity.STOP_ONLY;

        Collection<FarmArea> allAreas = FarmAreaManager.getInstance().getAllAreas();
        StoreStop firstSeedStop = hasAnyFarmSeedsOrCrops(player)
            ? findNextSeedOrCropStop(player, level, allAreas, visitedStoreChests)
            : null;

        BlockPos fertChest = FarmAreaManager.getInstance().getFertilizerChestPos();
        boolean needsToolsStore = hasAnyFarmGearTools(player) && fertChest != null;

        if (firstSeedStop == null && !needsToolsStore) {
            if (hasAnyFarmGearTools(player) && fertChest == null) {
                sendChat(client, "§e[Bot] تنبيه: لم يُحدد صندوق السماد لإيداع الفأس الزراعي والسماد (/bot farm fertilizer chest set).");
            }
            return false;
        }

        if (firstSeedStop != null) {
            this.storeSubStage = StoreSubStage.SEEDS_AND_CROPS;
            this.activeStoreStop = firstSeedStop;
            sendChat(client, "§e[Bot] جارٍ إيداع جميع الحبوب والمحاصيل ومعدات الزراعة قبل الانتقال إلى §b"
                + pendingActivity.getArabicSummary() + "§e...");
        } else {
            this.storeSubStage = StoreSubStage.FERTILIZER_TOOLS;
            this.activeStoreStop = null;
            sendChat(client, "§e[Bot] جارٍ إيداع معدات الزراعة (الفأس والسماد) في صندوق السماد قبل الانتقال إلى §b"
                + pendingActivity.getArabicSummary() + "§e...");
        }
        return true;
    }

    /**
     * تنفيذ نبضة واحدة من مرحلة إيداع الحبوب والمعدات قبل مغادرة الزراعة.
     *
     * @return true عند اكتمال المرحلة بالكامل وجاهزية إنهاء الزراعة والانتقال للنشاط التالي.
     */
    public boolean tickStoreFarmGear(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            ChestApproachDelegate approachDelegate,
            Runnable stopMovementCallback,
            Runnable onAfterChestCloseCooldown) {
        if (storeSubStage == StoreSubStage.NONE) {
            return true;
        }

        if (storeSubStage == StoreSubStage.SEEDS_AND_CROPS) {
            return tickStoreSeedsAndCrops(client, player, level, gameMode, approachDelegate, stopMovementCallback, onAfterChestCloseCooldown);
        }

        return tickStoreFertilizerTools(client, player, level, gameMode, approachDelegate, stopMovementCallback, onAfterChestCloseCooldown);
    }

    private boolean tickStoreSeedsAndCrops(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            ChestApproachDelegate approachDelegate,
            Runnable stopMovementCallback,
            Runnable onAfterChestCloseCooldown) {
        Collection<FarmArea> allAreas = FarmAreaManager.getInstance().getAllAreas();
        if (activeStoreStop == null) {
            activeStoreStop = findNextSeedOrCropStop(player, level, allAreas, visitedStoreChests);
            if (activeStoreStop == null) {
                return transitionToFertilizerToolsPhase(client, player);
            }
            storeTimeoutTicks = 0;
        }

        if (BotContainerHelper.hasOpenContainer(player)) {
            if (stopMovementCallback != null) stopMovementCallback.run();
            StoreStop currentStop = activeStoreStop;
            Predicate<ItemStack> countFilter = s -> currentStop.matchesItem(s.getItem());
            BotContainerHelper.StepResult result = transferSession.stepDeposit(
                client,
                player,
                gameMode,
                countFilter,
                (slotId, stack) -> currentStop.matchesItem(stack.getItem())
            );
            if (!result.finished()) {
                return false;
            }

            markChestVisited(level, visitedStoreChests, currentStop.chestPos());
            activeStoreStop = null;
            storeTimeoutTicks = 0;
            if (onAfterChestCloseCooldown != null) onAfterChestCloseCooldown.run();

            if (result.actualMovedItems() > 0) {
                sendChat(client, "§a[Bot] تم إيداع §e" + result.actualMovedItems()
                    + " §aحبة في صندوق §b" + currentStop.role().getArabicLabel()
                    + "§a لمزرعة §e" + currentStop.area().getName() + "§a.");
            }

            StoreStop nextStop = hasAnyFarmSeedsOrCrops(player)
                ? findNextSeedOrCropStop(player, level, allAreas, visitedStoreChests)
                : null;
            if (nextStop != null) {
                activeStoreStop = nextStop;
                return false;
            }
            return transitionToFertilizerToolsPhase(client, player);
        } else {
            transferSession.reset();
        }

        storeTimeoutTicks++;
        boolean blockOk = approachDelegate.navigateAndOpen(client, player, level, gameMode, activeStoreStop.chestPos());
        if (!blockOk || storeTimeoutTicks > 400) {
            markChestVisited(level, visitedStoreChests, activeStoreStop.chestPos());
            activeStoreStop = null;
            storeTimeoutTicks = 0;
            StoreStop nextStop = hasAnyFarmSeedsOrCrops(player)
                ? findNextSeedOrCropStop(player, level, allAreas, visitedStoreChests)
                : null;
            if (nextStop != null) {
                activeStoreStop = nextStop;
                return false;
            }
            return transitionToFertilizerToolsPhase(client, player);
        }
        return false;
    }

    private boolean transitionToFertilizerToolsPhase(Minecraft client, LocalPlayer player) {
        activeStoreStop = null;
        storeTimeoutTicks = 0;
        transferSession.reset();
        offhandPrepTicks = 0;

        BlockPos fertChest = FarmAreaManager.getInstance().getFertilizerChestPos();
        if (!hasAnyFarmGearTools(player)) {
            storeSubStage = StoreSubStage.NONE;
            return true;
        }
        if (fertChest == null) {
            sendChat(client, "§e[Bot] لا يوجد صندوق سماد محدد لإيداع الفأس الزراعي والسماد (/bot farm fertilizer chest set). متابعة الانتقال...");
            storeSubStage = StoreSubStage.NONE;
            return true;
        }

        storeSubStage = StoreSubStage.FERTILIZER_TOOLS;
        sendChat(client, "§e[Bot] يتوجه البوت الآن إلى صندوق السماد لإيداع معدات الزراعة (الفأس والسماد)...");
        return false;
    }

    private boolean tickStoreFertilizerTools(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            ChestApproachDelegate approachDelegate,
            Runnable stopMovementCallback,
            Runnable onAfterChestCloseCooldown) {
        BlockPos fertChest = FarmAreaManager.getInstance().getFertilizerChestPos();
        if (fertChest == null || !hasAnyFarmGearTools(player)) {
            storeSubStage = StoreSubStage.NONE;
            return true;
        }

        // نقل الفأس الزراعي من اليد اليسرى إلى الحقيبة قبل فتح الصندوق لأن شاشة الصندوق لا تتضمن خانة اليد اليسرى
        if (!BotContainerHelper.hasOpenContainer(player) && BotContainerHelper.isHoe(player.getOffhandItem())) {
            if (offhandPrepTicks == 0) {
                BotContainerHelper.moveOffhandHoeToInventory(player, gameMode);
                offhandPrepTicks = 2;
                return false;
            }
            offhandPrepTicks--;
            return false;
        }
        offhandPrepTicks = 0;

        if (BotContainerHelper.hasOpenContainer(player)) {
            if (stopMovementCallback != null) stopMovementCallback.run();
            Predicate<ItemStack> gearFilter = BotContainerHelper::isFarmGearForFertilizerChest;
            BotContainerHelper.StepResult result = transferSession.stepDeposit(
                client,
                player,
                gameMode,
                gearFilter,
                (slotId, stack) -> gearFilter.test(stack)
            );
            if (!result.finished()) {
                return false;
            }

            if (onAfterChestCloseCooldown != null) onAfterChestCloseCooldown.run();
            if (result.actualMovedItems() > 0) {
                sendChat(client, "§a[Bot] تم إيداع معدات الزراعة في صندوق السماد بنجاح! (" + result.actualMovedItems() + " عنصر)");
            } else {
                sendChat(client, "§e[Bot] صندوق السماد ممتلئ أو لا يقبل مزيداً من معدات الزراعة؛ متابعة الانتقال...");
            }
            storeSubStage = StoreSubStage.NONE;
            return true;
        } else {
            transferSession.reset();
        }

        storeTimeoutTicks++;
        boolean blockOk = approachDelegate.navigateAndOpen(client, player, level, gameMode, fertChest);
        if (!blockOk || storeTimeoutTicks > 400) {
            sendChat(client, !blockOk
                ? "§e[Bot] صندوق السماد المحدد غير موجود في مكانه؛ متابعة الانتقال..."
                : "§e[Bot] تعذر فتح صندوق السماد خلال المهلة؛ متابعة الانتقال...");
            storeSubStage = StoreSubStage.NONE;
            return true;
        }
        return false;
    }

    /**
     * تنفيذ نبضة واحدة من مرحلة استرجاع الفأس الزراعي من صندوق السماد عند العودة للزراعة.
     *
     * @return true عند انتهاء المرحلة والجاهزية للانتقال لمرحلة العمل الزراعي.
     */
    public boolean tickFetchFarmGear(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            ChestApproachDelegate approachDelegate,
            Runnable stopMovementCallback,
            Runnable onAfterChestCloseCooldown) {
        if (fetchTargetChestPos == null || BotContainerHelper.hasHoe(player)) {
            fetchTargetChestPos = null;
            transferSession.reset();
            return true;
        }

        if (BotContainerHelper.hasOpenContainer(player)) {
            if (stopMovementCallback != null) stopMovementCallback.run();
            BotContainerHelper.StepResult result = transferSession.stepWithdraw(
                client,
                player,
                gameMode,
                BotContainerHelper::isHoe,
                1,
                true,
                BotContainerHelper::getHoeScore
            );
            if (!result.finished()) {
                return false;
            }

            fetchTargetChestPos = null;
            fetchTimeoutTicks = 0;
            if (onAfterChestCloseCooldown != null) onAfterChestCloseCooldown.run();

            if (result.actualMovedItems() > 0) {
                sendChat(client, "§a[Bot] تم أخذ الفأس الزراعي من صندوق السماد بنجاح! بدء العمل في المزارع...");
            } else {
                sendChat(client, "§e[Bot] لم يتم العثور على فأس زراعي متاح في صندوق السماد (أو الحقيبة ممتلئة)؛ بدء الزراعة بما هو متاح...");
            }
            return true;
        } else {
            transferSession.reset();
        }

        fetchTimeoutTicks++;
        boolean blockOk = approachDelegate.navigateAndOpen(client, player, level, gameMode, fetchTargetChestPos);
        if (!blockOk || fetchTimeoutTicks > 400) {
            sendChat(client, !blockOk
                ? "§e[Bot] صندوق السماد المحدد غير موجود في مكانه؛ استئناف الزراعة..."
                : "§e[Bot] تعذر فتح صندوق السماد لجلب الفأس خلال المهلة؛ استئناف الزراعة...");
            fetchTargetChestPos = null;
            fetchTimeoutTicks = 0;
            transferSession.reset();
            return true;
        }
        return false;
    }

    /**
     * إتمام مغادرة الزراعة وتشغيل النشاط المؤجّل (إن وجد) مع تجهيز الدرع في اليد اليسرى.
     */
    public void launchPendingActivityAfterFarmStop(Minecraft client, PendingActivity activity) {
        if (client != null && client.player != null && client.gameMode != null
                && !BotEquipmentHelper.isCriticalHealthForTotem(client.player)
                && !playerHasShieldInOffhand(client.player)) {
            BotEquipmentHelper.ensureInOffhand(client.player, client.gameMode, s -> s.is(Items.SHIELD));
        }

        if (activity == null || activity.type() == PendingActivityType.NONE) {
            sendChat(client, "§a[Bot] اكتمل إيداع الحبوب ومعدات الزراعة وتم إيقاف وضع الزراعة بنجاح.");
            return;
        }

        switch (activity.type()) {
            case FOLLOW -> BotFollowController.getInstance().startFollowingImmediate(client, activity.followPlayerName());
            case HUNT -> MobHuntController.getInstance().startImmediate(client, activity.huntMode());
            default -> {}
        }
    }

    private static boolean playerHasShieldInOffhand(LocalPlayer player) {
        return player != null && player.getOffhandItem().is(Items.SHIELD);
    }

    private StoreStop findNextSeedOrCropStop(
            LocalPlayer player,
            ClientLevel level,
            Collection<FarmArea> allAreas,
            Set<BlockPos> visited) {
        if (player == null || allAreas == null || allAreas.isEmpty()) return null;

        // فحص التطابق التخصصي الصارم: كل مزرعة تستقبل فقط محاصيلها وبذورها دون خلط صناديق المحاصيل الأخرى عند الامتلاء
        for (FarmArea area : allAreas) {
            Set<FarmCrop> areaCrops = FarmBotController.getInstance().collectCropsInArea(level, area);
            boolean isAuto = area.getTargetCrop() == null;
            boolean hasDedicatedSeeds = !area.getSeedChests().isEmpty();

            Set<FarmCrop> excludedOutputs = EnumSet.noneOf(FarmCrop.class);
            Set<FarmCrop> excludedSeeds = EnumSet.noneOf(FarmCrop.class);
            for (FarmArea other : allAreas) {
                if (other == area) continue;
                Set<FarmCrop> otherCrops = FarmBotController.getInstance().collectCropsInArea(level, other);
                if (!other.getCropChests().isEmpty()) {
                    excludedOutputs.addAll(otherCrops);
                }
                if (!other.getSeedChests().isEmpty() || !other.getCropChests().isEmpty()) {
                    for (FarmCrop c : otherCrops) {
                        if (c.hasDistinctSeedItem()) {
                            excludedSeeds.add(c);
                        }
                    }
                }
            }
            excludedOutputs.removeAll(areaCrops);
            excludedSeeds.removeAll(areaCrops);

            for (BlockPos seedChest : area.getSeedChests()) {
                if (FarmAreaManager.containsStorageContainer(level, visited, seedChest)) continue;
                Set<FarmCrop> seedCrops = EnumSet.noneOf(FarmCrop.class);
                for (FarmCrop c : areaCrops) {
                    if (c.hasDistinctSeedItem()) seedCrops.add(c);
                }
                StoreStop candidate = new StoreStop(
                    area, seedChest, FarmArea.ChestRole.SEED,
                    EnumSet.noneOf(FarmCrop.class), seedCrops,
                    excludedOutputs, excludedSeeds,
                    false, isAuto
                );
                if (inventoryMatchesStop(player, candidate)) {
                    return candidate;
                }
            }

            for (BlockPos cropChest : area.getCropChests()) {
                if (FarmAreaManager.containsStorageContainer(level, visited, cropChest)) continue;
                Set<FarmCrop> seedCrops = EnumSet.noneOf(FarmCrop.class);
                if (!hasDedicatedSeeds) {
                    for (FarmCrop c : areaCrops) {
                        if (c.hasDistinctSeedItem()) seedCrops.add(c);
                    }
                }
                StoreStop candidate = new StoreStop(
                    area, cropChest, FarmArea.ChestRole.CROP,
                    areaCrops, seedCrops,
                    excludedOutputs, excludedSeeds,
                    isAuto, isAuto && !hasDedicatedSeeds
                );
                if (inventoryMatchesStop(player, candidate)) {
                    return candidate;
                }
            }
        }

        return null;
    }

    private static boolean inventoryMatchesStop(LocalPlayer player, StoreStop stop) {
        if (player == null || stop == null) return false;
        Inventory inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack stack = inv.getItem(i);
            if (!stack.isEmpty() && stop.matchesItem(stack.getItem())) {
                return true;
            }
        }
        return false;
    }

    private static void markChestVisited(ClientLevel level, Set<BlockPos> visited, BlockPos pos) {
        if (pos == null || visited == null) return;
        visited.add(pos.immutable());
        BlockPos half = FarmAreaManager.getConnectedChestHalf(level, pos);
        if (half != null) {
            visited.add(half);
        }
    }

    private static void sendChat(Minecraft client, String message) {
        if (client != null && client.player != null) {
            client.player.sendSystemMessage(Component.literal(message));
        }
    }
}
