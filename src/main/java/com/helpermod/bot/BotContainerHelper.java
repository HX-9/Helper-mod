package com.helpermod.bot;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.HoeItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.ItemEnchantments;

import java.util.HashSet;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * وحدة مستقلة للتعامل الآمن والمنظم مع الحاويات والصناديق ومعدات الزراعة:
 * - تضمن انتظار مزامنة السيرفر قبل النقل (WAIT_SYNC) وانتظار التأكيد قبل الإغلاق (WAIT_CLOSE).
 * - تتحقق من وجود مساحة فعلية في الصندوق أو الحقيبة قبل إرسال حزم QUICK_MOVE.
 * - تقيس عدد الحبات المنقولة فعلياً من الحقيبة لتفادي العدادات الوهمية وحلقات الفتح/الإغلاق اللانهائية.
 */
public final class BotContainerHelper {

    private static final int SYNC_WAIT_TICKS = 3;
    private static final int CLOSE_WAIT_TICKS = 4;
    private static final int MAX_TRANSFER_TICKS = 45;
    private static final int MAX_DEPOSIT_CLICKS_PER_TICK = 2;

    private BotContainerHelper() {}

    public static boolean hasOpenContainer(LocalPlayer player) {
        return player != null
            && player.containerMenu != null
            && player.containerMenu != player.inventoryMenu;
    }

    public static boolean canStacksMerge(ItemStack existing, ItemStack incoming) {
        if (incoming == null || incoming.isEmpty()) return false;
        if (existing == null || existing.isEmpty()) return true;
        if (existing.getMaxStackSize() <= 1 || incoming.getMaxStackSize() <= 1) return false;
        return existing.is(incoming.getItem())
            && existing.getCount() < existing.getMaxStackSize()
            && existing.getEnchantments().equals(incoming.getEnchantments());
    }

    public static boolean canChestAcceptItem(AbstractContainerMenu menu, LocalPlayer player, ItemStack stack) {
        if (menu == null || player == null || stack == null || stack.isEmpty()) return false;
        Inventory playerInv = player.getInventory();
        for (int i = 0; i < menu.slots.size(); i++) {
            Slot slot = menu.getSlot(i);
            if (slot.container == playerInv) continue;
            if (canStacksMerge(slot.getItem(), stack)) {
                return true;
            }
        }
        return false;
    }

    public static boolean canInventoryAcceptItem(LocalPlayer player, ItemStack stack) {
        if (player == null || stack == null || stack.isEmpty()) return false;
        Inventory inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            if (canStacksMerge(inv.getItem(i), stack)) {
                return true;
            }
        }
        return false;
    }

    public static int countMatchingInPlayerInventory(
            LocalPlayer player,
            Predicate<ItemStack> matcher,
            boolean includeOffhand) {
        if (player == null || matcher == null) return 0;
        int total = 0;
        if (includeOffhand) {
            ItemStack offhand = player.getOffhandItem();
            if (!offhand.isEmpty() && matcher.test(offhand)) {
                total += offhand.getCount();
            }
        }
        Inventory inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack stack = inv.getItem(i);
            if (!stack.isEmpty() && matcher.test(stack)) {
                total += stack.getCount();
            }
        }
        return total;
    }

    public static boolean isHoe(ItemStack stack) {
        return stack != null
            && !stack.isEmpty()
            && (stack.getItem() instanceof HoeItem || stack.is(ItemTags.HOES));
    }

    public static boolean hasHoe(LocalPlayer player) {
        if (player == null) return false;
        if (isHoe(player.getOffhandItem())) return true;
        Inventory inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            if (isHoe(inv.getItem(i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * تقييم الفأس الزراعي لاختيار أفضل فأس متاح عند سحبه من صندوق السماد.
     */
    public static int getHoeScore(ItemStack stack) {
        if (!isHoe(stack)) return 0;
        int base;
        if (stack.is(Items.NETHERITE_HOE)) {
            base = 70;
        } else if (stack.is(Items.DIAMOND_HOE)) {
            base = 60;
        } else if (stack.is(Items.IRON_HOE)) {
            base = 50;
        } else if (stack.is(Items.STONE_HOE)) {
            base = 30;
        } else if (stack.is(Items.GOLDEN_HOE)) {
            base = 20;
        } else if (stack.is(Items.WOODEN_HOE)) {
            base = 10;
        } else {
            var id = BuiltInRegistries.ITEM.getKey(stack.getItem());
            if (id != null && "minecraft".equals(id.getNamespace()) && "copper_hoe".equals(id.getPath())) {
                base = 40;
            } else {
                base = 15;
            }
        }
        int enchantBonus = 0;
        ItemEnchantments enchants = stack.getEnchantments();
        if (enchants != null && !enchants.isEmpty()) {
            for (var entry : enchants.entrySet()) {
                enchantBonus += Math.max(1, entry.getIntValue()) * 2;
            }
        }
        return base + enchantBonus;
    }

    /**
     * معدات الزراعة المخصصة للإيداع في صندوق السماد عند مغادرة الزراعة (الفأس الزراعي والسماد).
     */
    public static boolean isFarmGearForFertilizerChest(ItemStack stack) {
        return stack != null && !stack.isEmpty() && (isHoe(stack) || stack.is(Items.BONE_MEAL));
    }

    /**
     * نقل الفأس الزراعي من اليد اليسرى (Offhand) إلى الحقيبة قبل فتح صندوق السماد،
     * مع تفضيل استبداله بالدرع إن وُجد درع في الحقيبة، لأن شاشة الصندوق لا تعرض خانة اليد اليسرى.
     */
    public static boolean moveOffhandHoeToInventory(LocalPlayer player, MultiPlayerGameMode gameMode) {
        if (player == null || gameMode == null) return false;
        if (!isHoe(player.getOffhandItem())) {
            return true;
        }
        if (player.containerMenu != player.inventoryMenu) {
            return false;
        }

        // 1. إذا كان هناك درع في الحقيبة، نضعه في اليد اليسرى فينتقل الفأس تلقائياً للحقيبة
        if (!BotEquipmentHelper.isCriticalHealthForTotem(player)) {
            if (BotEquipmentHelper.ensureInOffhand(player, gameMode, s -> s.is(Items.SHIELD))) {
                return true;
            }
        }

        int containerId = player.inventoryMenu.containerId;
        Inventory inv = player.getInventory();

        // 2. البحث عن خانة فارغة في الحقيبة الرئيسية ثم الهوتبار
        for (int i = 9; i < 36; i++) {
            if (inv.getItem(i).isEmpty()) {
                gameMode.handleContainerInput(containerId, i, BotEquipmentHelper.OFFHAND_SLOT_INDEX, ContainerInput.SWAP, player);
                return true;
            }
        }
        for (int i = 0; i < 9; i++) {
            if (inv.getItem(i).isEmpty()) {
                gameMode.handleContainerInput(containerId, 36 + i, BotEquipmentHelper.OFFHAND_SLOT_INDEX, ContainerInput.SWAP, player);
                return true;
            }
        }

        // 3. في حال كانت الحقيبة ممتلئة بالكامل، نبدله مع آخر خانة في الحقيبة ليتمكن الصندوق من استقباله
        gameMode.handleContainerInput(containerId, 35, BotEquipmentHelper.OFFHAND_SLOT_INDEX, ContainerInput.SWAP, player);
        return true;
    }

    /**
     * تجهيز يد وحالة اللاعب قبل النقر الأيمن على الصندوق لمنع فشل الفتح بسبب التسلل أو حمل كتلة.
     */
    public static void prepareForChestInteract(Minecraft client, LocalPlayer player) {
        if (client != null && client.options != null) {
            client.options.keyShift.setDown(false);
        }
        if (player != null) {
            int safeSlot = BotEquipmentHelper.findSafeInteractionSlot(player);
            if (safeSlot != -1 && safeSlot != player.getInventory().getSelectedSlot()) {
                BotEquipmentHelper.selectHotbarSlot(player, safeSlot);
            }
        }
    }

    public record StepResult(boolean finished, int actualMovedItems, int clicksSent) {
        public static final StepResult IN_PROGRESS = new StepResult(false, 0, 0);
    }

    /**
     * جلسة نقل منظمة لحاوية مفتوحة تمنع الإغلاق الفوري، وتنتظر المزامنة، وتقيس النقل الفعلي.
     */
    public static final class ChestTransferSession {
        private enum Phase {
            IDLE,
            WAIT_SYNC,
            TRANSFERRING,
            WAIT_CLOSE
        }

        private Phase phase = Phase.IDLE;
        private int phaseTicks = 0;
        private int transferTicks = 0;
        private int activeContainerId = -1;
        private int initialMatchingItems = 0;
        private int clicksSent = 0;
        private final Set<Integer> attemptedSlotIds = new HashSet<>();

        public void reset() {
            phase = Phase.IDLE;
            phaseTicks = 0;
            transferTicks = 0;
            activeContainerId = -1;
            initialMatchingItems = 0;
            clicksSent = 0;
            attemptedSlotIds.clear();
        }

        public boolean isActive() {
            return phase != Phase.IDLE;
        }

        /**
         * تنفيذ خطوة إيداع منظمة من حقيبة اللاعب إلى الصندوق المفتوح حالياً.
         */
        public StepResult stepDeposit(
                Minecraft client,
                LocalPlayer player,
                MultiPlayerGameMode gameMode,
                Predicate<ItemStack> itemCountFilter,
                BiPredicate<Integer, ItemStack> slotDepositFilter) {
            if (client == null || !hasOpenContainer(player) || gameMode == null) {
                reset();
                return StepResult.IN_PROGRESS;
            }

            AbstractContainerMenu menu = player.containerMenu;
            if (phase == Phase.IDLE || activeContainerId != menu.containerId) {
                reset();
                activeContainerId = menu.containerId;
                phase = Phase.WAIT_SYNC;
                BotGlobalManager.getInstance().notifyBotContainerInteraction();
                return StepResult.IN_PROGRESS;
            }

            if (phase == Phase.WAIT_SYNC) {
                phaseTicks++;
                if (phaseTicks >= SYNC_WAIT_TICKS) {
                    initialMatchingItems = countMatchingInPlayerInventory(player, itemCountFilter, false);
                    phase = Phase.TRANSFERRING;
                    phaseTicks = 0;
                }
                return StepResult.IN_PROGRESS;
            }

            if (phase == Phase.TRANSFERRING) {
                transferTicks++;
                if (!menu.getCarried().isEmpty() || transferTicks > MAX_TRANSFER_TICKS) {
                    phase = Phase.WAIT_CLOSE;
                    phaseTicks = 0;
                    return StepResult.IN_PROGRESS;
                }

                Inventory playerInv = player.getInventory();
                int clickedThisTick = 0;

                for (int slotId = 0; slotId < menu.slots.size(); slotId++) {
                    if (clickedThisTick >= MAX_DEPOSIT_CLICKS_PER_TICK) {
                        break;
                    }
                    if (attemptedSlotIds.contains(slotId)) {
                        continue;
                    }
                    Slot slot = menu.getSlot(slotId);
                    if (slot.container != playerInv) {
                        continue;
                    }
                    ItemStack stack = slot.getItem();
                    if (stack.isEmpty()) {
                        continue;
                    }
                    if (!slotDepositFilter.test(slotId, stack)) {
                        continue;
                    }
                    if (!canChestAcceptItem(menu, player, stack)) {
                        attemptedSlotIds.add(slotId);
                        continue;
                    }

                    attemptedSlotIds.add(slotId);
                    gameMode.handleContainerInput(menu.containerId, slotId, 0, ContainerInput.QUICK_MOVE, player);
                    clicksSent++;
                    clickedThisTick++;
                }

                if (clickedThisTick == 0) {
                    phase = Phase.WAIT_CLOSE;
                    phaseTicks = 0;
                }
                return StepResult.IN_PROGRESS;
            }

            // Phase.WAIT_CLOSE
            phaseTicks++;
            if (phaseTicks < CLOSE_WAIT_TICKS) {
                return StepResult.IN_PROGRESS;
            }

            int finalCount = countMatchingInPlayerInventory(player, itemCountFilter, false);
            int actualMoved = Math.max(0, initialMatchingItems - finalCount);
            int totalClicks = clicksSent;

            BotGlobalManager.getInstance().notifyBotContainerInteraction();
            player.closeContainer();
            reset();
            return new StepResult(true, actualMoved, totalClicks);
        }

        /**
         * تنفيذ خطوة سحب منظمة من الصندوق المفتوح إلى حقيبة اللاعب.
         */
        public StepResult stepWithdraw(
                Minecraft client,
                LocalPlayer player,
                MultiPlayerGameMode gameMode,
                Predicate<ItemStack> itemFilter,
                int maxItemsToTake,
                boolean pickBestSingle,
                ToIntFunction<ItemStack> scoreFn) {
            if (client == null || !hasOpenContainer(player) || gameMode == null) {
                reset();
                return StepResult.IN_PROGRESS;
            }

            AbstractContainerMenu menu = player.containerMenu;
            if (phase == Phase.IDLE || activeContainerId != menu.containerId) {
                reset();
                activeContainerId = menu.containerId;
                phase = Phase.WAIT_SYNC;
                BotGlobalManager.getInstance().notifyBotContainerInteraction();
                return StepResult.IN_PROGRESS;
            }

            if (phase == Phase.WAIT_SYNC) {
                phaseTicks++;
                if (phaseTicks >= SYNC_WAIT_TICKS) {
                    initialMatchingItems = countMatchingInPlayerInventory(player, itemFilter, false);
                    phase = Phase.TRANSFERRING;
                    phaseTicks = 0;
                }
                return StepResult.IN_PROGRESS;
            }

            if (phase == Phase.TRANSFERRING) {
                transferTicks++;
                if (!menu.getCarried().isEmpty() || transferTicks > MAX_TRANSFER_TICKS) {
                    phase = Phase.WAIT_CLOSE;
                    phaseTicks = 0;
                    return StepResult.IN_PROGRESS;
                }

                int gainedSoFar = Math.max(0, countMatchingInPlayerInventory(player, itemFilter, false) - initialMatchingItems);
                if (gainedSoFar >= maxItemsToTake) {
                    phase = Phase.WAIT_CLOSE;
                    phaseTicks = 0;
                    return StepResult.IN_PROGRESS;
                }

                Inventory playerInv = player.getInventory();
                if (pickBestSingle) {
                    int bestSlotId = -1;
                    int bestScore = Integer.MIN_VALUE;
                    for (int slotId = 0; slotId < menu.slots.size(); slotId++) {
                        if (attemptedSlotIds.contains(slotId)) continue;
                        Slot slot = menu.getSlot(slotId);
                        if (slot.container == playerInv) continue;
                        ItemStack stack = slot.getItem();
                        if (stack.isEmpty() || !itemFilter.test(stack)) continue;
                        if (!canInventoryAcceptItem(player, stack)) continue;
                        int score = scoreFn != null ? scoreFn.applyAsInt(stack) : 1;
                        if (score > bestScore) {
                            bestScore = score;
                            bestSlotId = slotId;
                        }
                    }

                    if (bestSlotId != -1) {
                        attemptedSlotIds.add(bestSlotId);
                        gameMode.handleContainerInput(menu.containerId, bestSlotId, 0, ContainerInput.QUICK_MOVE, player);
                        clicksSent++;
                    }
                    phase = Phase.WAIT_CLOSE;
                    phaseTicks = 0;
                    return StepResult.IN_PROGRESS;
                }

                int chosenSlotId = -1;
                for (int slotId = 0; slotId < menu.slots.size(); slotId++) {
                    if (attemptedSlotIds.contains(slotId)) continue;
                    Slot slot = menu.getSlot(slotId);
                    if (slot.container == playerInv) continue;
                    ItemStack stack = slot.getItem();
                    if (stack.isEmpty() || !itemFilter.test(stack)) continue;
                    if (!canInventoryAcceptItem(player, stack)) continue;
                    chosenSlotId = slotId;
                    break;
                }

                if (chosenSlotId != -1) {
                    attemptedSlotIds.add(chosenSlotId);
                    gameMode.handleContainerInput(menu.containerId, chosenSlotId, 0, ContainerInput.QUICK_MOVE, player);
                    clicksSent++;
                } else {
                    phase = Phase.WAIT_CLOSE;
                    phaseTicks = 0;
                }
                return StepResult.IN_PROGRESS;
            }

            // Phase.WAIT_CLOSE
            phaseTicks++;
            if (phaseTicks < CLOSE_WAIT_TICKS) {
                return StepResult.IN_PROGRESS;
            }

            int finalCount = countMatchingInPlayerInventory(player, itemFilter, false);
            int actualGained = Math.max(0, finalCount - initialMatchingItems);
            int totalClicks = clicksSent;

            BotGlobalManager.getInstance().notifyBotContainerInteraction();
            player.closeContainer();
            reset();
            return new StepResult(true, actualGained, totalClicks);
        }
    }
}
