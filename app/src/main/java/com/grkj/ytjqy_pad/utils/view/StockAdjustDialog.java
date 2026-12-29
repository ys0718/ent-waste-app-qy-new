package com.grkj.ytjqy_pad.utils.view;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.support.annotation.NonNull;
import android.support.v4.content.ContextCompat;
import android.text.TextUtils;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListPopupWindow;
import android.widget.PopupWindow;
import android.widget.TextView;

import com.grkj.ytjqy_pad.R;
import com.grkj.ytjqy_pad.mvp.model.ParamListBean;
import com.grkj.ytjqy_pad.utils.common.ToastUtil;

import java.util.ArrayList;
import java.util.List;

/**
 * 确认库存调整弹窗
 * 出库量与原入库量不一致时弹出，需选择库存调整理由后保存
 * 下拉数据为字典"产生库存量调整原因"（getParamList 返回某一项的 childList）
 * 圆角卡片实现参照 RoundCornerDialog，横竖屏分别使用 layout-land/layout-port 下的 dialog_stock_adjust
 */

public class StockAdjustDialog extends AlertDialog implements View.OnClickListener {

    //当前正在展示的实例，用于单例去重
    private static StockAdjustDialog showingDialog;

    private TextView tvRkpch;
    private TextView tvRkl;
    private TextView tvCkl;
    private TextView tvReason;
    private ImageView ivReasonArrow;
    private LinearLayout llReason;

    private String rkpch = "", rkl = "", ckl = "", jldw = "";
    private List<ParamListBean> reasonList = new ArrayList<>();
    private ParamListBean selectReason;
    private ListPopupWindow reasonPopup;

    /**
     * @param context 上下文对象
     */
    public StockAdjustDialog(@NonNull Context context) {
        super(context);
    }

    @Override
    public void show() {
        //已有提示框正在展示时，不重复展示
        if (showingDialog != null && showingDialog.isShowing()) {
            return;
        }
        super.show();
        showingDialog = this;
    }

    @Override
    public void dismiss() {
        if (reasonPopup != null && reasonPopup.isShowing()) {
            reasonPopup.dismiss();
        }
        super.dismiss();
        if (showingDialog == this) {
            showingDialog = null;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.dialog_stock_adjust);
        //设置背景透明，不然会出现白色直角问题
        Window window = getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        setCanceledOnTouchOutside(false);
        //设置参数必须在show之后，不然没有效果
        WindowManager.LayoutParams params = window.getAttributes();
        params.width = WindowManager.LayoutParams.MATCH_PARENT;
        params.height = WindowManager.LayoutParams.WRAP_CONTENT;
        window.setAttributes(params);

        //初始化布局控件
        tvRkpch = findViewById(R.id.tv_rkpch);
        tvRkl = findViewById(R.id.tv_rkl);
        tvCkl = findViewById(R.id.tv_ckl);
        tvReason = findViewById(R.id.tv_reason);
        ivReasonArrow = findViewById(R.id.iv_reason_arrow);
        llReason = findViewById(R.id.ll_reason);

        findViewById(R.id.iv_close).setOnClickListener(this);
        llReason.setOnClickListener(this);
        findViewById(R.id.ll_save).setOnClickListener(this);

        applyBatchInfo();
    }


    /**
     * 设置批次信息，show前后均可调用
     *
     * @param rkpch 入库批次号
     * @param rkl   原入库量
     * @param ckl   出库量
     * @param jldw  计量单位
     */
    public void setBatchInfo(String rkpch, String rkl, String ckl, String jldw) {
        this.rkpch = rkpch == null ? "" : rkpch;
        this.rkl = rkl == null ? "" : rkl;
        this.ckl = ckl == null ? "" : ckl;
        this.jldw = jldw == null ? "" : jldw;
        applyBatchInfo();
    }

    //回显批次信息，原入库量与出库量后拼接计量单位
    private void applyBatchInfo() {
        if (tvRkpch == null) {//布局尚未初始化，onCreate时会再调用
            return;
        }
        tvRkpch.setText(rkpch);
        tvRkl.setText(rkl + jldw);
        tvCkl.setText(ckl + jldw);
    }

    /**
     * 设置库存调整理由列表，show前后均可调用
     *
     * @param list 库存调整理由列表
     */
    public void setReasonList(List<ParamListBean> list) {
        reasonList = list == null ? new ArrayList<ParamListBean>() : list;
        //已选理由不在新列表中时清除选中
        if (selectReason != null && !containsReason(selectReason)) {
            selectReason = null;
            if (tvReason != null) {
                tvReason.setText("");
            }
        }
    }

    private boolean containsReason(ParamListBean bean) {
        for (ParamListBean item : reasonList) {
            if (item != null && TextUtils.equals(item.code, bean.code)) {
                return true;
            }
        }
        return false;
    }

    private OnSaveListener onSaveListener;

    /**
     * 设置保存按钮的监听
     *
     * @param onSaveListener 监听
     */
    public void setOnSaveListener(OnSaveListener onSaveListener) {
        this.onSaveListener = onSaveListener;
    }

    @Override
    public void onClick(View view) {
        switch (view.getId()) {
            //关闭
            case R.id.iv_close:
                dismiss();
                break;
            //库存调整理由下拉
            case R.id.ll_reason:
                showReasonPopup();
                break;
            //保存
            case R.id.ll_save:
                if (selectReason == null) {
                    ToastUtil.showToast(getContext(), "请选择库存调整理由！");
                    return;
                }
                if (onSaveListener != null) {
                    onSaveListener.onSave(selectReason);
                } else {
                    dismiss();
                }
                break;
        }
    }

    //展示库存调整理由下拉列表
    private void showReasonPopup() {
        if (reasonList.size() == 0) {
            ToastUtil.showToast(getContext(), "暂无库存调整理由数据！");
            return;
        }

        if (reasonPopup == null) {
            reasonPopup = new ListPopupWindow(getContext());
            reasonPopup.setBackgroundDrawable(ContextCompat.getDrawable(getContext(), R.drawable.bg_kc_tz_popup));
            reasonPopup.setOnItemClickListener(new AdapterView.OnItemClickListener() {
                @Override
                public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                    if (position < 0 || position >= reasonList.size()) {
                        return;
                    }
                    selectReason = reasonList.get(position);
                    tvReason.setText(selectReason.value);
                    reasonPopup.dismiss();
                }
            });
            reasonPopup.setOnDismissListener(new PopupWindow.OnDismissListener() {
                @Override
                public void onDismiss() {
                    //收起时恢复边框与箭头状态
                    llReason.setSelected(false);
                    ivReasonArrow.animate().rotation(0).setDuration(150).start();
                }
            });
        }

        //列表仅展示字典项名称，选中时按位置取回对应项
        List<String> reasonNames = new ArrayList<>();
        for (int i = 0; i < reasonList.size(); i++) {
            reasonNames.add(reasonList.get(i).value);
        }
        reasonPopup.setAdapter(new ArrayAdapter<String>(getContext(), R.layout.item_kc_tz_reason, reasonNames));
        reasonPopup.setAnchorView(llReason);
        //宽度：不小于下拉框宽度，且至少为内容区宽度的一半，保证长理由可读
        int width = Math.max(llReason.getWidth(), getContentWidth() / 2 * 3);
        reasonPopup.setWidth(width);
        //向左扩展，右边与下拉框对齐，避免超出屏幕
        reasonPopup.setHorizontalOffset(llReason.getWidth() - width);
        reasonPopup.show();
        llReason.setSelected(true);
        ivReasonArrow.animate().rotation(180).setDuration(150).start();
    }

    //弹窗内容区域宽度
    private int getContentWidth() {
        View content = findViewById(android.R.id.content);
        return content == null ? 0 : content.getWidth();
    }

    /**
     * 保存按钮点击的监听接口
     */
    public interface OnSaveListener {
        void onSave(ParamListBean reason);
    }

}
