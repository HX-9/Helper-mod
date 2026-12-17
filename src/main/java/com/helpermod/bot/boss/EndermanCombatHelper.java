package com.helpermod.bot.boss;

import com.helpermod.bot.BotEquipmentHelper;
import com.helpermod.bot.hunt.MobTypeRegistry;
import com.helpermod.bot.path.FarmPathfinder;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.UUID;

/**
 * مساعد التكتيكات المتخصصة لقتال وصيد Enderman:
 * - منع استخدام القوس/النشاب ضده (يتفادى المقذوفات تلقائياً).
 * - تصويب النظر نحو الجذع/القدمين لتفادي استثارة Enderman الآخرين.
 * - الاستدراج الذكي (Aggro Pull) بالنظر القصير لعيني Enderman بعيد محدد.
 * - البحث عن سقف منخفض بارتفاع بلوكتين (2-Block Shelter) للقتال الآمن تحته.
 * - درع الماء الآمن (Water Bucket Safety): يضع الماء تحت قدميه مباشرة ويثبّت نفسه فوق بلوكة المصدر
 *   (حيث التيار = 0) حتى لا يدفعه الماء نحو Enderman أو الحافة، ثم يلتقط الماء فور زوال الخطر.
 */
public final class EndermanCombatHelper {

    private BlockPos placedWaterSourcePos = null;
    private int waterPlacedTicks = 0;
    private int waterActionCooldown = 0;

    private UUID aggroPullTargetUuid = null;
    private int aggroPullTicks = 0;

    public static boolean isEnderman(Entity entity) {
        return entity != null && "minecraft:enderman".equals(MobTypeRegistry.getCanonicalMobId(entity));
    }

    public static double getSafeAimY(LivingEntity enderman) {
        return enderman != null ? (enderman.getY() + 0.85) : 0.0;
    }

    public void tickCooldowns() {
        if (waterActionCooldown > 0) waterActionCooldown--;
        if (placedWaterSourcePos != null) waterPlacedTicks++;
    }

    public void reset() {
        placedWaterSourcePos = null;
        waterPlacedTicks = 0;
        waterActionCooldown = 0;
        aggroPullTargetUuid = null;
        aggroPullTicks = 0;
    }

    public boolean hasActiveWaterShield() {
        return placedWaterSourcePos != null;
    }

    public BlockPos getPlacedWaterSourcePos() {
        return placedWaterSourcePos;
    }

    /**
     * التحقق من أن الموقع محاط بسقف بارتفاع بلوكتين (يسمح للبوت بالوقوف ويمنع Enderman الذي طوله 2.9 بلوكة من الدخول).
     */
    public static boolean isTwoBlockRoofShelter(ClientLevel level, BlockPos feetPos) {
        if (level == null || feetPos == null) return false;
        BlockPos floorPos = feetPos.below();
        BlockState floor = level.getBlockState(floorPos);
        if (floor.isAir() || FarmPathfinder.isHazard(floor) || FarmPathfinder.isFenceOrWall(floor)
                || floor.getCollisionShape(level, floorPos).isEmpty()) {
            return false;
        }
        if (!FarmPathfinder.isFeetPassable(level, feetPos) || !FarmPathfinder.isPassable(level, feetPos.above())) {
            return false;
        }
        BlockState ceiling = level.getBlockState(feetPos.above(2));
        return !ceiling.isAir() && !FarmPathfinder.isHazard(ceiling)
            && !ceiling.getCollisionShape(level, feetPos.above(2)).isEmpty();
    }

    /**
     * البحث عن أقرب ملاذ بسقف ارتفاعه بلوكتين في نطاق radius بلوكة أفقياً حول البوت.
     */
    public static BlockPos findNearbyTwoBlockRoof(ClientLevel level, LocalPlayer player, int radius) {
        if (level == null || player == null) return null;
        BlockPos origin = player.blockPosition();
        if (isTwoBlockRoofShelter(level, origin)) {
            return origin;
        }
        BlockPos best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (int dy = -2; dy <= 2; dy++) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos cand = origin.offset(dx, dy, dz);
                    if (!isTwoBlockRoofShelter(level, cand)) continue;
                    // التأكد من عدم الوقوف على حافة هاوية
                    if (!isSafeFlatAreaForWater(level, cand, 1)) continue;
                    double d = player.distanceToSqr(cand.getX() + 0.5, cand.getY(), cand.getZ() + 0.5);
                    if (d < bestDistSq) {
                        bestDistSq = d;
                        best = cand.immutable();
                    }
                }
            }
        }
        return best;
    }

    /**
     * التحقق من أن الأرض حول الموقع آمنة ومستوية بما يكفي لوضع ماء دون خطر الدفع نحو الـ Void أو الحفر العميقة.
     */
    public static boolean isSafeFlatAreaForWater(ClientLevel level, BlockPos center, int checkRadius) {
        if (level == null || center == null) return false;
        for (int dx = -checkRadius; dx <= checkRadius; dx++) {
            for (int dz = -checkRadius; dz <= checkRadius; dz++) {
                boolean foundFloor = false;
                for (int dy = 0; dy >= -3; dy--) {
                    BlockPos p = center.offset(dx, dy - 1, dz);
                    BlockState st = level.getBlockState(p);
                    if (FarmPathfinder.isHazard(st)) {
                        return false;
                    }
                    if (!st.isAir() && !st.getCollisionShape(level, p).isEmpty()) {
                        foundFloor = true;
                        break;
                    }
                }
                if (!foundFloor) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * عدّ Enderman القريبين ضمن نطاق معين.
     */
    public static int countNearbyEndermen(ClientLevel level, LocalPlayer player, double radius) {
        if (level == null || player == null) return 0;
        int count = 0;
        AABB box = player.getBoundingBox().inflate(radius, 4.0, radius);
        for (LivingEntity e : level.getEntitiesOfClass(LivingEntity.class, box)) {
            if (e.isAlive() && !e.isRemoved() && isEnderman(e)) {
                count++;
            }
        }
        return count;
    }

    /**
     * الاستدراج الذكي لـ Enderman بعيد (10 - 32 بلوكة) بنظرة قصيرة إلى عينيه ثم خفض النظر فوراً.
     *
     * @return true أثناء تنفيذ نظرة الاستدراج
     */
    public boolean tryAggroPull(LocalPlayer player, LivingEntity enderman) {
        if (player == null || !isEnderman(enderman) || !player.hasLineOfSight(enderman)) {
            return false;
        }
        double dist = player.distanceTo(enderman);
        if (dist < 9.0 || dist > 32.0) {
            return false;
        }
        if (aggroPullTargetUuid != null && aggroPullTargetUuid.equals(enderman.getUUID())) {
            if (aggroPullTicks > 0) {
                aggroPullTicks--;
                BotEquipmentHelper.smoothLookAt(player, enderman.getX(), enderman.getEyeY(), enderman.getZ(), 70.0f);
                return true;
            }
            return false;
        }
        aggroPullTargetUuid = enderman.getUUID();
        aggroPullTicks = 5;
        BotEquipmentHelper.smoothLookAt(player, enderman.getX(), enderman.getEyeY(), enderman.getZ(), 70.0f);
        return true;
    }

    /**
     * إدارة درع الماء الآمن ضد Enderman:
     * - عند الحاجة الطارئة (صحة منخفضة أو عدة Enderman): يضع مصدر الماء تحت قدميه مباشرة (بعد التأكد من عدم قرب الحافة).
     * - أثناء وجود الماء: يثبّت البوت نفسه فوق بلوكة المصدر نفسها (حيث التيار = 0) فلا يدفعه التيار نحو Enderman أبداً.
     * - عند زوال الخطر القريب أو انتهاء المدة: يلتقط الماء فوراً بالدلو الفارغ.
     *
     * @return true إذا كان Helper يدير وضع/التقاط الماء أو التثبيت فوق المصدر في هذه التكة
     */
    public boolean tickSafeWaterShield(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            boolean emergencyNeeded) {
        if (client == null || player == null || level == null || gameMode == null) {
            return false;
        }

        // 1. إذا كان هناك مصدر ماء موضوع حالياً: تثبيت البوت فوق بلوكة المصدر أو التقاطه عند زوال الخطر
        if (placedWaterSourcePos != null) {
            boolean waterStillThere = FarmPathfinder.isWater(level, placedWaterSourcePos);
            if (!waterStillThere || player.distanceToSqr(Vec3.atCenterOf(placedWaterSourcePos)) > 6.0 * 6.0) {
                placedWaterSourcePos = null;
                waterPlacedTicks = 0;
                return false;
            }

            boolean nearbyDanger = countNearbyEndermen(level, player, 5.5) > 0;
            boolean shouldPickup = (!emergencyNeeded && !nearbyDanger && waterPlacedTicks >= 20) || waterPlacedTicks > 180;

            if (shouldPickup && waterActionCooldown <= 0) {
                if (tryPickupWaterSource(client, player, level, gameMode, placedWaterSourcePos)) {
                    placedWaterSourcePos = null;
                    waterPlacedTicks = 0;
                    waterActionCooldown = 15;
                    return true;
                }
            }

            // التثبيت الدقيق فوق مركز بلوكة المصدر (التيار = 0) حتى لا يدفعه الماء المتدفق نحو Enderman!
            if (emergencyNeeded || nearbyDanger) {
                holdCenterOnWaterSource(client, player, placedWaterSourcePos);
                return false; // السماح بضرب أي Enderman يقترب بينما البوت ثابت فوق بلوكة المصدر
            }
            return false;
        }

        // 2. وضع درع الماء عند الطوارئ فقط (بشرط توفر دلو ماء + أرضية آمنة بعيدة عن الحافة + ليس تحت سقف)
        if (!emergencyNeeded || waterActionCooldown > 0 || !player.onGround()) {
            return false;
        }
        BlockPos feet = player.blockPosition();
        if (FarmPathfinder.isWater(level, feet) || isTwoBlockRoofShelter(level, feet)) {
            return false;
        }
        if (!isSafeFlatAreaForWater(level, feet, 3)) {
            return false;
        }
        if (findItemSlot(player, Items.WATER_BUCKET) == -1) {
            return false;
        }

        if (tryPlaceWaterUnderFeet(client, player, level, gameMode, feet)) {
            placedWaterSourcePos = feet.immutable();
            waterPlacedTicks = 0;
            waterActionCooldown = 12;
            return true;
        }
        return false;
    }

    /**
     * التقاط مصدر الماء الموضوع سابقاً عند انتهاء القتال أو قبل الانطلاق لهدف بعيد.
     */
    public boolean pickupActiveWaterIfAny(Minecraft client, LocalPlayer player, ClientLevel level, MultiPlayerGameMode gameMode) {
        if (placedWaterSourcePos == null || client == null || player == null || level == null || gameMode == null) {
            return false;
        }
        if (!FarmPathfinder.isWater(level, placedWaterSourcePos)
                || player.distanceToSqr(Vec3.atCenterOf(placedWaterSourcePos)) > 5.0 * 5.0) {
            placedWaterSourcePos = null;
            waterPlacedTicks = 0;
            return false;
        }
        if (waterActionCooldown > 0) {
            return true;
        }
        if (tryPickupWaterSource(client, player, level, gameMode, placedWaterSourcePos)) {
            placedWaterSourcePos = null;
            waterPlacedTicks = 0;
            waterActionCooldown = 12;
        }
        return true;
    }

    private static void holdCenterOnWaterSource(Minecraft client, LocalPlayer player, BlockPos sourcePos) {
        double cx = sourcePos.getX() + 0.5;
        double cz = sourcePos.getZ() + 0.5;
        double dx = cx - player.getX();
        double dz = cz - player.getZ();
        double offSq = dx * dx + dz * dz;

        client.options.keyShift.setDown(false);
        client.options.keySprint.setDown(false);
        player.setSprinting(false);
        client.options.keyDown.setDown(false);
        client.options.keyLeft.setDown(false);
        client.options.keyRight.setDown(false);
        client.options.keyJump.setDown(false);

        if (offSq > 0.04) {
            BotEquipmentHelper.smoothLookAt(player, cx, player.getEyeY() - 0.5, cz, 80.0f);
            client.options.keyUp.setDown(true);
        } else {
            client.options.keyUp.setDown(false);
        }
    }

    private static boolean tryPlaceWaterUnderFeet(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            BlockPos feetPos) {
        if (!BotEquipmentHelper.ensureBestInMainHand(player, gameMode, s -> !s.isEmpty() && s.is(Items.WATER_BUCKET) ? 1 : 0, 1, 6)) {
            return false;
        }
        BotEquipmentHelper.releaseMovementKeys(client);
        BlockPos floorPos = feetPos.below();
        double tx = floorPos.getX() + 0.5;
        double ty = floorPos.getY() + 1.0;
        double tz = floorPos.getZ() + 0.5;
        BotEquipmentHelper.smoothLookAt(player, tx, ty, tz, 180.0f);
        player.setXRot(88.0f);

        BlockHitResult hit = new BlockHitResult(new Vec3(tx, ty, tz), Direction.UP, floorPos, false);
        gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
        gameMode.useItem(player, InteractionHand.MAIN_HAND);
        player.swing(InteractionHand.MAIN_HAND);
        return true;
    }

    private static boolean tryPickupWaterSource(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            BlockPos sourcePos) {
        if (!BotEquipmentHelper.ensureBestInMainHand(player, gameMode, s -> !s.isEmpty() && s.is(Items.BUCKET) ? 1 : 0, 1, 6)) {
            return false;
        }
        BotEquipmentHelper.releaseMovementKeys(client);
        double tx = sourcePos.getX() + 0.5;
        double ty = sourcePos.getY() + 0.2;
        double tz = sourcePos.getZ() + 0.5;
        BotEquipmentHelper.smoothLookAt(player, tx, ty, tz, 180.0f);
        player.setXRot(85.0f);

        BlockHitResult hit = new BlockHitResult(new Vec3(tx, ty, tz), Direction.UP, sourcePos, false);
        gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
        gameMode.useItem(player, InteractionHand.MAIN_HAND);
        player.swing(InteractionHand.MAIN_HAND);
        return true;
    }

    /**
     * البحث السريع عن Enderman انتقل آنياً في محيط 18 بلوكة.
     */
    public static LivingEntity findTeleportedEnderman(ClientLevel level, LocalPlayer player, UUID targetUuid) {
        if (level == null || player == null || targetUuid == null) return null;
        AABB box = player.getBoundingBox().inflate(18.0, 8.0, 18.0);
        for (LivingEntity e : level.getEntitiesOfClass(LivingEntity.class, box)) {
            if (e.isAlive() && !e.isRemoved() && targetUuid.equals(e.getUUID())) {
                return e;
            }
        }
        return null;
    }

    private static int findItemSlot(LocalPlayer player, Item item) {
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
}
